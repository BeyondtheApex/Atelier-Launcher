package dev.flutterlauncher.home

import org.json.JSONException
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.security.MessageDigest

/** Select the immutable package mirrors in a build or export. Other versions belong to edit history. */
class ProjectPackageLock @Throws(IOException::class) constructor(private val root: Path) {
    private val area = root.resolve(".launcher/packages")
    private data class Pin(val directory: Path, val sha256: String)
    private val selected = mutableMapOf<String, Pin>()

    init {
        val state = root.resolve(STATE)
        if (Files.exists(state)) {
            try {
                val doc = JSONObject(WorkspaceFiles.decode(WorkspaceFiles.bytes(state) ?: throw IOException("缺少包锁文件")))
                if (doc.getInt("version") != 1) throw IOException("本地包锁文件版本不受支持")
                val shared = doc.getJSONObject("shared")
                for (name in shared.keys()) {
                    val hash = shared.getJSONObject(name).getString("digest")
                    selected[name] = Pin(mirror(root, name, hash), hash)
                }
            } catch (bad: JSONException) { throw IOException("本地包锁文件损坏", bad) }
        }
    }

    fun includes(file: Path): Boolean {
        if (!file.startsWith(area)) return true
        val relative = area.relativize(file)
        if (relative.nameCount < 2) return false
        val pin = selected[relative.getName(0).toString()] ?: return false
        return file.startsWith(pin.directory)
    }

    @Throws(IOException::class)
    fun verify(graph: Map<String, Path>) {
        for ((name, pin) in selected) {
            if (graph[name] != pin.directory || digest(pin.directory) != pin.sha256)
                throw HostError("integrity_error", "包配置或源码与锁定摘要不符：$name")
        }
        if (graph.values.any { !includes(it) })
            throw HostError("integrity_error", "包配置引用了未锁定的发布版本")
    }

    companion object {
        const val STATE = ".launcher/package-lock.json"
        private val namePattern = Regex("[a-z_][a-z0-9_]{0,99}")
        private val hashPattern = Regex("[0-9a-f]{64}")

        @JvmStatic fun packageName(name: Any?): String {
            if (name !is String || !namePattern.matches(name))
                throw HostError("invalid_package", "包名需要使用 Dart 包名格式")
            return name
        }

        @JvmStatic fun mirror(root: Path, name: String, digest: String): Path {
            if (!hashPattern.matches(digest)) throw HostError("invalid_package", "包摘要无效")
            return root.resolve(".launcher/packages").resolve(packageName(name)).resolve(digest)
        }

        @JvmStatic @Throws(IOException::class)
        fun digest(root: Path): String {
            if (!Files.isDirectory(root, NOFOLLOW_LINKS))
                throw HostError("integrity_error", "缺少锁定的包源码目录：" + root.fileName)
            val hash = MessageDigest.getInstance("SHA-256")
            updateDigest(hash, root, { true })
            return hash.digest().toHexString()
        }

        /** Canonical encoding used for both package identities and project revision fingerprints. */
        @JvmStatic @Throws(IOException::class)
        fun updateDigest(hash: MessageDigest, root: Path, include: java.util.function.Predicate<Path>) =
            updateDigest(hash, root, include, null)

        fun updateDigest(hash: MessageDigest, root: Path, include: java.util.function.Predicate<Path>, requested: String?) {
            val buffer = ByteArray(65536)
            SharedSources.inputs(root, requested).use { paths ->
                paths.filter { include.test(it.logical) }.sorted(compareBy { it.logical }).forEach { (logical, path) ->
                    if (Files.isDirectory(path, NOFOLLOW_LINKS)) return@forEach
                    if (!Files.isRegularFile(path, NOFOLLOW_LINKS))
                        throw HostError("integrity_error", "源码含有链接或特殊文件")
                    val name = root.relativize(logical).toString().replace(File.separatorChar, '/').toByteArray()
                    hash.update(ByteBuffer.allocate(4).putInt(name.size).array())
                    hash.update(name)
                    hash.update(ByteBuffer.allocate(8).putLong(Files.size(path)).array())
                    Files.newInputStream(path, NOFOLLOW_LINKS).use { input ->
                        var count = input.read(buffer)
                        while (count >= 0) {
                            hash.update(buffer, 0, count)
                            count = input.read(buffer)
                        }
                    }
                }
            }
        }

        /** Check the actual extracted package graph immediately before the runner starts the frontend. */
        @JvmStatic @Throws(IOException::class)
        fun verifyInputs(root: Path): Map<String, Path> {
            val base = root.toRealPath()
            val config = base.resolve(".dart_tool/package_config.json")
            val graph = JSONObject(WorkspaceFiles.decode(WorkspaceFiles.bytes(config) ?: throw IOException("缺少包配置文件")))
            return resolvedGraph(base, config, graph).also { ProjectPackageLock(base).verify(it) }
        }

        @JvmStatic @Throws(IOException::class)
        fun resolvedGraph(base: Path, config: Path, graph: JSONObject): Map<String, Path> {
            if (graph.getInt("configVersion") != 2) throw IOException("不支持的 Dart 包配置版本")
            val packages = graph.getJSONArray("packages")
            val resolved = mutableMapOf<String, Path>()
            for (index in 0 until packages.length()) {
                val item = packages.getJSONObject(index)
                val dir = resolveDirectory(config.toUri(), item.getString("rootUri"), base)
                resolveDirectory(dir.toUri(), item.optString("packageUri", ""), base)
                if (resolved.put(item.getString("name"), dir) != null) throw IOException("重复的包名称")
            }
            return resolved
        }

        @JvmStatic @Throws(IOException::class)
        fun resolveDirectory(base: java.net.URI, value: String, root: Path): Path {
            val relative = java.net.URI.create(value)
            if (relative.isAbsolute || relative.authority != null || value.startsWith("/"))
                throw IOException("项目的包路径必须可迁移：$value")
            val path = SharedSources.contained(root, File(base.resolve(relative)).toPath())
            if (!path.startsWith(root) || !Files.isDirectory(path)) throw IOException("包目录无效：$value")
            return path
        }
    }
}
