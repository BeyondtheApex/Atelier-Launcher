package dev.flutterlauncher.home

import org.json.JSONException
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path

/** Compatibility of a portable project with the native plugins actually linked into the APK pair. */
class ProjectNativeDependencies(private val plugins: Map<String, Plugin>) {
    data class Plugin(val version: String, val digest: String, val metadataDigest: String? = null,
                      val dartClass: String? = null, val dartFile: String? = null)

    @Throws(IOException::class)
    fun inspect(directory: Path, projectName: String): List<Map<String, Any>> {
        val root = directory.toRealPath()
        val specs = linkedMapOf<String, DartPackageSpec>()
        var rootName = projectName
        try {
            for ((name, path) in ProjectPackageLock.verifyInputs(root)) {
                if (!Files.isRegularFile(path.resolve("pubspec.yaml"))) {
                    if (name in plugins) throw HostError("integrity_error", "已链接插件缺少 pubspec.yaml：$name")
                    continue
                }
                val spec = DartPackageSpec(path, false)
                if (spec.name != name) throw IOException("包声明名称与解析图不符：$name")
                specs[name] = spec
                if (path == root) rootName = name
            }
            return issues(rootName, specs)
        } catch (invalid: JSONException) {
            throw IOException("Dart 包配置无效", invalid)
        } catch (invalid: IllegalArgumentException) {
            throw IOException("Dart 包配置无效", invalid)
        }
    }

    @Throws(IOException::class)
    fun issues(root: String, specs: Map<String, DartPackageSpec>, metadataOnly: Set<String> = emptySet()): List<Map<String, Any>> {
        val paths = mutableMapOf(root to root)
        val queue = ArrayDeque<String>()
        queue.addLast(root)
        while (queue.isNotEmpty()) {
            val name = queue.removeFirst()
            val spec = specs[name] ?: continue
            val deps = DartPackageSpec.mapping(spec.fields["dependencies"])
            if (name == root) deps.putAll(DartPackageSpec.mapping(spec.fields["dev_dependencies"]))
            for (dep in deps.keys) {
                if (dep in paths) continue
                paths[dep] = paths.getValue(name) + " → " + dep
                queue.addLast(dep)
            }
        }
        val issues = mutableListOf<Map<String, Any>>()
        for ((name, spec) in specs) {
            val need = spec.nativeRequirement()
            val plugin = plugins[spec.name]
            if (need == null && plugin == null) continue
            val known = plugin?.takeIf { name == spec.name && name != root }
            if (known != null && known.version == spec.version) {
                val expected = if (name in metadataOnly) known.metadataDigest else known.digest
                if (expected != null && expected == ProjectPackageLock.digest(spec.root)) continue
            }
            val requirement = when {
                known != null -> "需要宿主内置 ${spec.name} ${known.version} 的匹配源码"
                need != null -> "需要集成 $need 的宿主版本"
                else -> "包名与解析图不匹配"
            }
            issues.add(mapOf("name" to spec.name, "version" to spec.version,
                "path" to (paths[name] ?: "$root → $name"), "requirement" to requirement))
        }
        return issues
    }

    companion object {
        @JvmStatic fun requireCompatible(issues: List<Map<String, Any>>) {
            if (issues.isEmpty()) return
            val message = buildString {
                for (issue in issues) {
                    if (length >= 4096) {
                        append("\n另见完整依赖检查")
                        break
                    }
                    if (isNotEmpty()) append('\n')
                    append(issue["path"]).append(" · ").append(issue["version"]).append("：").append(issue["requirement"])
                }
            }
            throw HostError("native_required", message, issues)
        }
    }
}
