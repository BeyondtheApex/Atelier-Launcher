package dev.flutterlauncher.home

import android.content.Context
import org.json.JSONException
import org.json.JSONObject
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.util.Collections

/** A source declaration describes the operations requested by a project and each contributing package. */
class ShellCapabilities {
    private val owners = linkedMapOf<String, MutableList<String>>()
    private val contributors = sortedMapOf<String, MutableList<String>>()

    fun sources(): Map<String, List<String>> = Collections.unmodifiableMap(contributors)
    fun declarations(): Map<String, List<String>> = Collections.unmodifiableMap(owners)
    fun allows(operation: String) = operation in owners
    fun scope(): String = JSONObject(contributors.mapValues { (_, names) -> names.distinct().sorted() }).toString()

    private fun add(manifest: Path, owner: String, source: String) {
        val document = read(manifest)
        if (!document.has("capabilities")) return
        val list = document.getJSONArray("capabilities")
        for (index in 0 until list.length()) {
            val op = list[index]
            if (op !is String || op.isEmpty() || op.length > 128) throw IOException("$owner 声明了无效的操作名称")
            val declared = owners.getOrPut(op) { mutableListOf() }
            if (owner !in declared) declared.add(owner)
            val origins = contributors.getOrPut(op) { mutableListOf() }
            if (source !in origins) origins.add(source)
        }
    }

    @Throws(IOException::class)
    fun save(destination: Path) {
        Files.write(destination, document().toString().toByteArray())
    }

    fun document(): JSONObject = JSONObject().put("format", 2).put("declarations", JSONObject(owners))
        .put("sources", JSONObject(contributors))

    companion object {
        @JvmStatic @Throws(IOException::class)
        fun fromProject(directory: Path, name: String, config: Path): ShellCapabilities {
            val caps = ShellCapabilities()
            try {
                val root = directory.toRealPath()
                caps.add(root.resolve("launcher.json"), name, "壳")
                val packages = read(config).getJSONArray("packages")
                val base = config.toRealPath().toUri()
                for (index in 0 until packages.length()) {
                    val pkg = packages.getJSONObject(index)
                    val dir = ProjectPackageLock.resolveDirectory(base, pkg.getString("rootUri"), root)
                    val manifest = dir.resolve("launcher.json")
                    if (dir != root && Files.isRegularFile(manifest)) {
                        val owner = pkg.getString("name")
                        caps.add(manifest, owner, "包 · $owner")
                    }
                }
            } catch (invalid: JSONException) { throw IOException("能力清单无效", invalid) }
            return caps
        }

        private fun read(file: Path): JSONObject {
            val bytes = WorkspaceFiles.bytes(file) ?: throw IOException("缺少元数据：" + file.fileName)
            return JSONObject(bytes.toString(Charsets.UTF_8))
        }

        @JvmStatic @Throws(IOException::class)
        fun load(file: Path): ShellCapabilities = try {
            parse(read(file))
        } catch (invalid: JSONException) { throw IOException("产物能力记录损坏", invalid) }

        @JvmStatic @Throws(IOException::class)
        fun builtin(context: Context): ShellCapabilities = try {
            context.assets.open("builtin-declarations.json").bufferedReader().use { parse(JSONObject(it.readText())) }
        } catch (invalid: JSONException) { throw IOException("内置能力清单无效", invalid) }

        fun parse(document: JSONObject): ShellCapabilities {
            val caps = ShellCapabilities()
            if (document.optInt("format") == 2) {
                readMap(document.getJSONObject("declarations"), caps.owners, "")
                readMap(document.getJSONObject("sources"), caps.contributors, "")
                if (caps.owners.keys != caps.contributors.keys) throw IOException("声明来源不完整")
            } else {
                readMap(document, caps.owners, "")
                readMap(document, caps.contributors, "旧版来源 · ")
            }
            return caps
        }

        private fun readMap(document: JSONObject, target: MutableMap<String, MutableList<String>>, prefix: String) {
            for (op in document.keys()) {
                val names = document.getJSONArray(op)
                target[op] = MutableList(names.length()) { index -> prefix + names.getString(index) }
            }
        }
    }
}
