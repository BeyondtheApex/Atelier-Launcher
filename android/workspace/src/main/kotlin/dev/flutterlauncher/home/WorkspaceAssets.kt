package dev.flutterlauncher.home

import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path

/** Flutter assets selected by a project's portable package configuration, including density variants. */
class WorkspaceAssets(private val root: Path, config: Path) {
    val files = linkedMapOf<String, Path>()
    val manifest = linkedMapOf<String, List<Map<String, Any>>>()
    val fonts = JSONArray()
    var material = false
        private set
    private val packages = ProjectPackageLock.resolvedGraph(root, config,
        JSONObject(WorkspaceFiles.decode(WorkspaceFiles.bytes(config) ?: throw IOException("缺少资源包图"))))

    fun templateFiles(): java.util.function.Predicate<Path> {
        val assets = files.values.toMutableSet()
        val options = root.resolve("l10n.yaml")
        if (Files.isRegularFile(options)) {
            val settings = DartPackageSpec.readYaml(options)
            (settings["header-file"] as? String)?.let { header ->
                assets.add(root.resolve(settings["arb-dir"] as? String ?: "lib/l10n").resolve(header).normalize())
            }
        }
        return java.util.function.Predicate { file ->
            val relative = root.relativize(file)
            val name = file.fileName.toString()
            file in assets || name.endsWith(".dart") || name.endsWith(".arb") || name == "l10n.yaml" ||
                name.startsWith("LICENSE") || name.startsWith("NOTICE") || name == "pubspec.yaml" ||
                name == "launcher.json" || relative.startsWith(".launcher/packages") ||
                relative.toString() in setOf(".dart_tool/package_config.json", ProjectPackageLock.STATE, "pubspec_overrides.yaml", "pubspec.lock")
        }
    }

    init {
        collect(root, "")
        for ((name, directory) in packages) {
            DartPackageSpec.name(name)
            if (directory != root) collect(directory, "packages/$name/")
        }
    }

    private fun asset(directory: Path, name: String): Path {
        if (name.startsWith('/') || '\\' in name || ".." in name.split('/')) throw IOException("无效的资源路径：$name")
        val path = if (name.startsWith("packages/")) {
            val parts = name.split('/', limit = 3)
            val pkg = packages[parts[1]]
            if (parts.size != 3 || pkg == null) throw IOException("未知资源包：$name")
            pkg.resolve("lib").resolve(parts[2])
        } else directory.resolve(name)
        return contained(path)
    }

    private fun contained(path: Path): Path = SharedSources.contained(root, path)

    private fun collect(directory: Path, prefix: String) {
        val spec = directory.resolve("pubspec.yaml")
        if (!Files.isRegularFile(spec)) return
        val flutter = DartPackageSpec.readYaml(spec)["flutter"] as? Map<*, *> ?: return
        if (flutter["uses-material-design"] == true) material = true
        for (item in flutter["assets"] as? List<*> ?: emptyList<Any>()) {
            val path = when (item) {
                is String -> item
                is Map<*, *> -> {
                    if ("transformers" in item) throw IOException("资源需要预构建转换")
                    item["path"] as? String ?: throw IOException("无效的资源声明")
                }
                else -> throw IOException("无效的资源声明")
            }
            val source = asset(directory, path)
            val key = prefix + path
            if (Files.isDirectory(source)) Files.list(source).use { children ->
                children.filter { Files.isRegularFile(it) }.sorted().forEach {
                    addVariants(key.trimEnd('/') + "/" + it.fileName, contained(it))
                }
            } else addVariants(key, source)
        }
        for (item in flutter["fonts"] as? List<*> ?: emptyList<Any>()) {
            val family = item as? Map<*, *> ?: throw IOException("无效的字体声明")
            val name = family["family"] as? String ?: throw IOException("字体缺少 family")
            val entries = family["fonts"] as? List<*> ?: throw IOException("无效的字体声明")
            val faces = JSONArray()
            for (entry in entries) {
                val font = entry as? Map<*, *> ?: throw IOException("无效的字体声明")
                val path = font["asset"] as? String ?: throw IOException("字体缺少 asset 字段")
                files[prefix + path] = asset(directory, path)
                faces.put(JSONObject(font).put("asset", prefix + path))
            }
            fonts.put(JSONObject().put("family", prefix + name).put("fonts", faces))
        }
    }

    private fun addVariants(key: String, source: Path) {
        files[key] = source
        val variants = mutableListOf<Map<String, Any>>(mapOf("asset" to key))
        Files.list(source.parent).use { siblings ->
            siblings.filter { Files.isDirectory(it) }.sorted().forEach { dir ->
                val scale = dir.fileName.toString()
                val variant = dir.resolve(source.fileName)
                if (scalePattern.matches(scale) && Files.isRegularFile(variant)) {
                    val path = key.take(key.lastIndexOf('/') + 1) + scale + "/" + source.fileName
                    files[path] = contained(variant)
                    variants.add(mapOf("asset" to path, "dpr" to scale.dropLast(1).toDouble()))
                }
            }
        }
        manifest[key] = variants
    }

    private companion object { val scalePattern = Regex("[0-9]+(?:\\.[0-9]+)?x") }
}
