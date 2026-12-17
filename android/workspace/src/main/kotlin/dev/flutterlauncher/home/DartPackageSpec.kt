package dev.flutterlauncher.home

import org.json.JSONException
import org.json.JSONObject
import org.json.JSONTokener
import org.yaml.snakeyaml.LoaderOptions
import org.yaml.snakeyaml.Yaml
import org.yaml.snakeyaml.constructor.SafeConstructor
import org.yaml.snakeyaml.error.YAMLException
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path

/** An offline package's metadata. Dart Pub evaluates constraints during resolution. */
class DartPackageSpec @Throws(IOException::class) constructor(@JvmField val root: Path, requireVersion: Boolean) {
    @JvmField val fields = readYaml(root.resolve("pubspec.yaml"))
    @JvmField val name = name(fields["name"])
    @JvmField val version = if (fields["version"] == null && !requireVersion) "0.0.0" else version(fields["version"])

    fun nativeRequirement(): String? {
        val plugin = mapping(fields["flutter"])["plugin"] as? Map<*, *>
        if (plugin != null && ("androidPackage" in plugin || (plugin["platforms"] as? Map<*, *>)?.containsKey("android") == true))
            return "Flutter Android 插件"
        return nativeFiles.firstOrNull { Files.exists(root.resolve(it)) }
    }

    @Throws(IOException::class, JSONException::class)
    fun capabilities(): List<String> {
        val manifest = WorkspaceFiles.bytes(root.resolve("launcher.json")) ?: return emptyList()
        val doc = JSONObject(WorkspaceFiles.decode(manifest))
        if (!doc.has("capabilities")) return emptyList()
        val array = doc.optJSONArray("capabilities") ?: throw HostError("invalid_package", "capabilities 应为操作名数组")
        val names = linkedSetOf<String>()
        for (i in 0 until array.length()) {
            val name = array.get(i)
            if (name !is String || name.length !in 1..128) throw HostError("invalid_package", "能力名称无效")
            names.add(name)
        }
        return names.toList()
    }

    companion object {
        private const val NUMBER = "(?:0|[1-9][0-9]*)"
        private const val SUFFIX = "[0-9A-Za-z-]+(?:[.][0-9A-Za-z-]+)*"
        private val versionPattern = Regex("$NUMBER[.]$NUMBER[.]$NUMBER(?:-$SUFFIX)?(?:[+]$SUFFIX)?")
        private val nativeFiles = listOf("hook/build.dart", "hook/link.dart", "android/build.gradle",
            "android/build.gradle.kts", "android/src/main/AndroidManifest.xml")

        @JvmStatic fun name(value: Any?): String = ProjectPackageLock.packageName(value)

        @JvmStatic fun version(value: Any?): String {
            if (value !is String || value.length > 120 || !versionPattern.matches(value))
                throw HostError("invalid_package", "包版本无效：$value")
            return value
        }

        @JvmStatic @Throws(IOException::class)
        fun readYaml(file: Path): MutableMap<String, Any?> {
            if (!Files.isRegularFile(file) || Files.size(file) > 2 * 1024 * 1024)
                throw IOException("缺少或无法读取 ${file.fileName}")
            val options = LoaderOptions().apply { isAllowDuplicateKeys = false; maxAliasesForCollections = 16 }
            try {
                return Files.newBufferedReader(file).use { mapping(Yaml(SafeConstructor(options)).load<Any?>(it)) }
            } catch (error: YAMLException) {
                // Some Android JSON writers escape slashes. Dart accepts these JSON manifests as YAML.
                val text = Files.newBufferedReader(file).use { it.readText() }.trim()
                if (text.startsWith("{")) {
                    try {
                        val parser = JSONTokener(text)
                        val json = parser.nextValue()
                        if (json is JSONObject && parser.nextClean() == '\u0000') return mapping(jsonValue(json))
                    } catch (_: JSONException) { /* Report the original YAML error. */ }
                }
                throw IOException("无法解析 ${file.fileName}：${error.message}", error)
            }
        }

        @JvmStatic fun mapping(value: Any?): MutableMap<String, Any?> {
            val result = linkedMapOf<String, Any?>()
            if (value == null) return result
            if (value !is Map<*, *>) throw HostError("invalid_package", "包元数据应为键值表")
            for ((key, item) in value) {
                if (key !is String) throw HostError("invalid_package", "包元数据键应为字符串")
                result[key] = item
            }
            return result
        }
    }
}
