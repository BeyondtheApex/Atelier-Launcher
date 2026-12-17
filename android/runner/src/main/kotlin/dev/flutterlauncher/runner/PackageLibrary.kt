package dev.flutterlauncher.runner

import android.content.Context
import android.os.ParcelFileDescriptor
import dev.flutterlauncher.contract.IRunner
import dev.flutterlauncher.contract.DocumentPipe
import dev.flutterlauncher.home.DartPackageSpec
import dev.flutterlauncher.home.HostError
import dev.flutterlauncher.home.PackageSources
import dev.flutterlauncher.home.ProjectPackageLock
import dev.flutterlauncher.home.ProjectArchive
import dev.flutterlauncher.home.WorkspaceFiles
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.StandardCopyOption.ATOMIC_MOVE

/** Requests are serialized by the runner's compiler executor. Only complete versions become visible. */
internal class PackageLibrary(private val context: Context) {
    private val root = context.filesDir.toPath().resolve("local-packages")

    private fun directory(name: String, version: String) =
        root.resolve(DartPackageSpec.name(name)).resolve(DartPackageSpec.version(version))

    private fun info(directory: Path): JSONObject {
        val bytes = WorkspaceFiles.bytes(directory.resolve("release.json"))
            ?: throw HostError("package_missing", "本地库中没有该版本")
        return JSONObject(WorkspaceFiles.decode(bytes))
    }

    private fun install(input: InputStream, expected: JSONObject? = null): JSONObject =
        install(expected) { source -> PackageSources.unpack(input, source) }

    private fun install(expected: JSONObject? = null, extract: (Path) -> Unit): JSONObject {
        val stage = Files.createTempDirectory(root, ".install-")
        try {
            val source = Files.createDirectory(stage.resolve("source"))
            extract(source)
            val descriptor = PackageSources.describe(source)
            val name = descriptor.getString("name")
            val version = descriptor.getString("version")
            val digest = descriptor.getString("digest")
            if (expected != null && (expected.getString("sha256") != digest || expected.getString("name") != name ||
                    expected.getString("version") != version)) throw HostError("integrity_error", "内置插件摘要不匹配")
            val target = directory(name, version)
            if (Files.exists(target, NOFOLLOW_LINKS)) {
                if (info(target).getString("digest") != digest) throw HostError("version_conflict", "同版本包含不同源码：$name $version")
            } else {
                Files.write(stage.resolve("release.json"), descriptor.toString().toByteArray())
                Files.createDirectories(target.parent)
                Files.move(stage, target, ATOMIC_MOVE)
            }
            return descriptor
        } finally {
            if (Files.exists(stage)) stage.toFile().deleteRecursively()
        }
    }

    private fun prepare() {
        Files.createDirectories(root)
        Files.newDirectoryStream(root, ".install-*").use { entries ->
            for (stage in entries) if (!stage.toFile().deleteRecursively()) throw IOException("无法清理包暂存目录")
        }
        val registry = context.assets.open("registry.json").bufferedReader().use { JSONArray(it.readText()) }
        for (index in 0 until registry.length()) {
            val plugin = registry.getJSONObject(index)
            val name = plugin.getString("name")
            val target = directory(name, plugin.getString("version"))
            if (!Files.isRegularFile(target.resolve("release.json"), NOFOLLOW_LINKS))
                context.assets.open("plugins/$name.zip").use { install(it, plugin) }
        }
    }

    fun publish(files: WorkspaceFiles, path: String): JSONObject {
        prepare()
        val source = files.resolve(path, true)
        return install { target -> PackageSources.copy(source.toRealPath(), target) }
    }

    fun installPin(root: Path, name: String, version: String, digest: String) {
        val target = ProjectPackageLock.mirror(root, name, digest)
        if (Files.isDirectory(target)) {
            if (ProjectPackageLock.digest(target) != digest) throw HostError("integrity_error", "锁定的源码被修改：$name")
            return
        }
        val source = directory(name, version)
        if (info(source).getString("digest") != digest) throw HostError("revision_conflict", "本地包版本已变化：$name")
        val stage = Files.createTempDirectory(context.cacheDir.toPath(), "package-copy-")
        try {
            PackageSources.copy(source.resolve("source"), stage)
            if (ProjectPackageLock.digest(stage) != digest) throw HostError("integrity_error", "库内源码摘要不匹配：$name")
            Files.createDirectories(target.parent)
            Files.move(stage, target, ATOMIC_MOVE)
        } finally { stage.toFile().deleteRecursively() }
    }

    fun checkout(files: WorkspaceFiles, name: String, version: String, path: String): String {
        val target = files.resolve(path, false)
        if (path.substringBefore('/') in setOf(".launcher", ".dart_tool"))
            throw HostError("invalid_scope", "请选择源码目录")
        if (Files.exists(target, NOFOLLOW_LINKS)) throw HostError("path_exists", "目标目录已存在：$path")
        prepare()
        val release = directory(name, version)
        val digest = info(release).getString("digest")
        val stage = Files.createTempDirectory(context.cacheDir.toPath(), "checkout-")
        try {
            PackageSources.copy(release.resolve("source"), stage)
            if (ProjectPackageLock.digest(stage) != digest) throw HostError("integrity_error", "库内源码摘要不匹配")
            Files.createDirectories(target.parent)
            Files.move(stage, target, ATOMIC_MOVE)
            return path
        } finally { stage.toFile().deleteRecursively() }
    }

    private fun restoreLock(archive: ParcelFileDescriptor): JSONObject {
        require(archive.statSize in 1..IRunner.MAX_PROJECT_ZIP_BYTES.toLong())
        val stage = Files.createTempDirectory(root, ".install-")
        try {
            ParcelFileDescriptor.AutoCloseInputStream(archive).use { ProjectArchive.extract(it, stage) }
            val bytes = WorkspaceFiles.bytes(stage.resolve(ProjectPackageLock.STATE)) ?: throw IOException("缺少包锁文件")
            val lock = JSONObject(WorkspaceFiles.decode(bytes))
            if (lock.getInt("version") != 1) throw IOException("不支持的包锁文件")
            val shared = lock.getJSONObject("shared")
            val pending = mutableListOf<Pair<Path, Path>>()
            for (name in shared.keys()) {
                val pin = shared.getJSONObject(name)
                val version = DartPackageSpec.version(pin.getString("version"))
                val digest = pin.getString("digest")
                val source = ProjectPackageLock.mirror(stage, name, digest)
                val descriptor = PackageSources.describe(source)
                if (descriptor.getString("digest") != digest || descriptor.getString("version") != version ||
                    descriptor.getString("name") != name) throw HostError("integrity_error", "归档中的包与锁文件不符：$name")
                val target = directory(name, version)
                if (Files.exists(target, NOFOLLOW_LINKS)) {
                    if (info(target).getString("digest") != digest)
                        throw HostError("version_conflict", "同版本包含不同源码：$name $version")
                } else {
                    val item = Files.createTempDirectory(stage, ".release-")
                    val clean = Files.createDirectory(item.resolve("source"))
                    PackageSources.copy(source, clean)
                    if (ProjectPackageLock.digest(clean) != digest)
                        throw HostError("integrity_error", "锁定包包含不可发布的文件：$name")
                    Files.write(item.resolve("release.json"), descriptor.toString().toByteArray())
                    pending.add(item to target)
                }
            }
            // Validate every version before publishing any. A retry reuses complete immutable versions.
            for ((item, target) in pending) {
                Files.createDirectories(target.parent)
                Files.move(item, target, ATOMIC_MOVE)
            }
            return JSONObject().put("verified", shared.length())
        } finally { stage.toFile().deleteRecursively() }
    }

    fun serve(operation: Int, name: String, version: String, archive: ParcelFileDescriptor?, reply: ParcelFileDescriptor) {
        prepare()
        val temporary = Files.createTempFile(context.cacheDir.toPath(), "package-result-", ".tmp")
        try {
            val result = try { when (operation) {
                IRunner.PACKAGE_LIST -> JSONArray().apply {
                    Files.newDirectoryStream(root).use { names ->
                        for (dir in names.sorted()) {
                            if (!Files.isDirectory(dir, NOFOLLOW_LINKS) || dir.fileName.toString().startsWith(".")) continue
                            Files.newDirectoryStream(dir).use { versions -> for (v in versions.sorted()) put(info(v)) }
                        }
                    }
                }
                IRunner.PACKAGE_INFO -> info(directory(name, version))
                IRunner.PACKAGE_RESTORE_LOCK -> restoreLock(requireNotNull(archive))
                IRunner.PACKAGE_IMPORT_STREAM -> install { destination ->
                    DocumentPipe.receive(requireNotNull(archive)) { PackageSources.unpack(it, destination) }
                }
                IRunner.PACKAGE_EXPORT -> {
                    val dir = directory(name, version)
                    info(dir)
                    Files.newOutputStream(temporary).use { ProjectArchive.write(dir.resolve("source"), it) { true } }
                    null
                }
                else -> throw HostError("unsupported", "未知包操作")
            }?.let { JSONObject().put("value", it) }
            } catch (error: Exception) {
                if (operation == IRunner.PACKAGE_EXPORT) throw error
                val code = if (error is IOException) "package_io" else HostError.from(error).code
                JSONObject().put("error", code).put("message", error.message.orEmpty().take(1024))
            }
            if (result != null) Files.write(temporary, result.toString().toByteArray())
            BuildOutput(reply).artifact(temporary)
        } finally {
            Files.deleteIfExists(temporary)
        }
    }
}
