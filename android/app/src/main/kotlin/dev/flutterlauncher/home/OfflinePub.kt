package dev.flutterlauncher.home

import android.content.Context
import org.json.JSONObject
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths

/** Pub edits metadata in a private transaction. The caller commits only the reviewed result. */
internal class OfflinePub(private val context: Context, private val sourceRoot: Path) : AutoCloseable {
    @JvmField val temp: Path = Files.createTempDirectory(context.cacheDir.toPath().toRealPath(), "pub-solve-")
    @JvmField val project: Path = temp.resolve("project")
    private val cache = temp.resolve("cache")
    private val flutter = temp.resolve("flutter")
    data class Candidate(val source: Path, val local: LocalPackages.Release?)
    @JvmField val sources = mutableMapOf<Path, Candidate>()
    @JvmField val unsupported = mutableMapOf<Path, String>()

    init {
        try {
            Files.createDirectories(project)
            write(flutter.resolve("bin/cache/flutter.version.json"), """{"flutterVersion":"3.50.1"}""")
            val root = DartPackageSpec(sourceRoot, false)
            for (key in listOf("dependencies", "dev_dependencies", "dependency_overrides"))
                dependencies(root.root, project, root.fields[key], true)
            if ("workspace" in root.fields || root.fields["resolution"] == "workspace")
                throw HostError("unsupported_workspace", "请导入可独立解析的桌面项目；Pub workspace 的成员应保留在同一工作区")
            Files.copy(sourceRoot.resolve("pubspec.yaml"), project.resolve("pubspec.yaml"))
        } catch (error: Exception) {
            close()
            throw error
        }
    }

    fun overrides(fields: Map<String, Any?>) {
        if (fields.isEmpty()) return
        if (fields.keys.any { it != "dependency_overrides" })
            throw HostError("unsupported_workspace", "覆盖文件含有无法在独立工程中解析的 workspace 或 resolution")
        dependencies(sourceRoot, project, fields["dependency_overrides"], true)
        writeManifest(project.resolve("pubspec_overrides.yaml"), JSONObject(fields))
    }

    fun candidate(source: Path, origin: String, version: String, checksum: String?, local: LocalPackages.Release?) {
        val spec = DartPackageSpec(source, false)
        val directory = when (origin) {
            "sdk" -> flutter.resolve("packages").resolve(spec.name)
            "path" -> project.resolve(sourceRoot.relativize(source))
            "hosted" -> {
                val release = spec.name + "-" + DartPackageSpec.version(version)
                if (!checksum.isNullOrEmpty()) write(cache.resolve("hosted-hashes/pub.dev/$release.sha256"), checksum)
                cache.resolve("hosted/pub.dev/$release")
            }
            else -> throw HostError("unsupported_source", "离线包来源尚不可用：$origin (${spec.name})")
        }
        projectSpec(spec, directory, local)
    }

    fun stageOverride(release: LocalPackages.Release, relative: Path) =
        projectSpec(DartPackageSpec(release.source(), true), project.resolve(relative), release)

    fun libraryCandidate(release: LocalPackages.Release) {
        val metadata = if (release.hasSource()) release.source() else {
            val directory = temp.resolve("catalog").resolve(release.name()).resolve(release.version())
            val info = release.info()
            val manifest = JSONObject().put("name", release.name()).put("version", release.version())
                .put("dependencies", info.getJSONObject("dependencies")).put("environment", info.getJSONObject("environment"))
            writeManifest(directory.resolve("pubspec.yaml"), manifest)
            directory
        }
        candidate(metadata, "hosted", release.version(), release.digest(), release)
    }

    private fun projectSpec(spec: DartPackageSpec, directory: Path, local: LocalPackages.Release?) {
        val prior = sources.putIfAbsent(directory, Candidate(spec.root, local))
        if (prior != null) {
            if (prior.source != spec.root) throw HostError("version_conflict", "本地来源中存在不同的 ${spec.name} ${spec.version}")
            return
        }
        val fields = JSONObject().put("name", spec.name).put("version", spec.version)
        for (key in listOf("environment", "dependencies")) {
            if (key in spec.fields) fields.put(key, JSONObject(DartPackageSpec.mapping(spec.fields[key])))
        }
        try {
            dependencies(spec.root, directory, spec.fields["dependencies"], local == null && directory.startsWith(project))
        } catch (invalid: HostError) {
            if (local == null || invalid.code != "unsupported_source") throw invalid
            unsupported[directory] = invalid.message.orEmpty()
            fields.remove("dependencies")
        }
        writeManifest(directory.resolve("pubspec.yaml"), fields)
    }

    private fun dependencies(from: Path, projected: Path, declarations: Any?, allowPath: Boolean) {
        for ((key, value) in DartPackageSpec.mapping(declarations)) {
            val name = DartPackageSpec.name(key)
            if (value == null || value is String) continue
            val data = DartPackageSpec.mapping(value)
            if (data["sdk"] == "flutter") continue
            val relative = data["path"]
            if (allowPath && relative is String) {
                val path = Paths.get(relative)
                val target = from.resolve(path).normalize()
                if (path.isAbsolute || !target.startsWith(sourceRoot) || !target.toRealPath().startsWith(sourceRoot))
                    throw HostError("invalid_scope", "依赖路径越出工作副本：$name")
                val destination = projected.resolve(path).normalize()
                if (destination == project || !destination.startsWith(project))
                    throw HostError("invalid_scope", "依赖路径无效：$name")
                val child = DartPackageSpec(target, false)
                if (child.name != name) throw HostError("invalid_package", "依赖名称与目标 pubspec 不符：$name")
                projectSpec(child, destination, null)
            } else {
                val hosted = data["hosted"]
                if (hosted != "https://pub.dev" && (hosted as? Map<*, *>)?.get("url") != "https://pub.dev")
                    throw HostError("unsupported_source", "离线发布依赖 $name 需要已缓存版本或工作副本内的 path")
            }
        }
    }

    fun solve(operation: String, name: String?, constraint: String?): JSONObject {
        if (name != null) DartPackageSpec.name(name)
        if (constraint != null && (constraint.length > 200 || !constraint.matches(Regex("[A-Za-z0-9.+*^<>= -]+"))))
            throw HostError("invalid_argument", "版本约束无效")
        return RunnerBuildClient.solve(context, temp, operation, name, constraint)
    }

    override fun close() = ShellProjects.removeTree(temp)

    companion object {
        // pub add can mix YAML keys into this JSON. SnakeYAML rejects Android's escaped slashes.
        fun writeManifest(path: Path, fields: JSONObject) = write(path, fields.toString().replace("\\/", "/"))

        @JvmStatic @Throws(IOException::class, org.json.JSONException::class)
        fun json(file: Path) = JSONObject(WorkspaceFiles.decode(WorkspaceFiles.bytes(file) ?: throw IOException("缺少文件：${file.fileName}")))

        @JvmStatic @Throws(IOException::class)
        fun write(file: Path, text: String) {
            Files.createDirectories(file.parent)
            Files.write(file, text.toByteArray())
        }
    }
}
