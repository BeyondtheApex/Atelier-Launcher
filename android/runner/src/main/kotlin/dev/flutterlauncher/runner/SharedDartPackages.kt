package dev.flutterlauncher.runner

import android.content.Context
import dev.flutterlauncher.home.DartPackageSpec
import dev.flutterlauncher.home.HostError
import dev.flutterlauncher.home.ProjectPackageLock
import dev.flutterlauncher.home.SharedSources
import dev.flutterlauncher.home.WorkspaceFiles
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.StandardCopyOption.ATOMIC_MOVE

/** Mutable sources are separate from immutable local releases. All mutations run on the compiler queue. */
internal class SharedDartPackages(private val context: Context, private val files: WorkspaceFiles) {
    private val root = files.root
    private val library = context.filesDir.toPath().toRealPath().resolve(SharedSources.LIBRARY)
    private val packages = root.resolve(SharedSources.DIRECTORY)

    private fun target(name: String) = SharedSources.target(root, name).also {
        check(it.parent == library)
    }

    private fun linked(): Set<String> {
        if (!Files.isDirectory(packages, NOFOLLOW_LINKS)) return emptySet()
        return Files.newDirectoryStream(packages).use { paths ->
            paths.filter { SharedSources.managed(root, it) }.map { it.fileName.toString() }.toSet()
        }
    }

    private val builtin = root.fileName.toString().startsWith("builtin-source-")
    private val grants = context.getSharedPreferences("source-links", Context.MODE_PRIVATE)
    private val key = if (builtin) "builtin" else root.parent.fileName.toString()

    /** Never infer a user grant from an old automatically created link. */
    fun sync() = synchronized(mounts) {
        val approved = grants.getStringSet(key, emptySet()).orEmpty()
        val existing = linked()
        for (name in existing - approved) Files.delete(packages.resolve(name))
        for (name in approved - existing) {
            val dest = packages.resolve(DartPackageSpec.name(name))
            if (!Files.exists(dest, NOFOLLOW_LINKS) && Files.isDirectory(target(name), NOFOLLOW_LINKS)) {
                files.resolve("packages", true)
                Files.createDirectories(packages)
                Files.createSymbolicLink(dest, target(name))
            }
        }
    }

    private companion object { val mounts = Any() }

    fun grant(name: String, enabled: Boolean): JSONObject = synchronized(mounts) {
        val source = target(name)
        val previous = grants.getStringSet(key, emptySet()).orEmpty()
        val next = if (enabled) {
            checkSource(source, name)
            val dest = files.resolve("packages/$name", false)
            if (name == "launcher_sdk" || Files.exists(dest, NOFOLLOW_LINKS) && !SharedSources.managed(root, dest))
                throw HostError("path_exists", "已有项目源码，无法链接：$name")
            previous + name
        } else previous - name
        if (!builtin) RunnerLinkFiles.closeProject(key)
        check(grants.edit().putStringSet(key, next).commit())
        try { sync() } catch (e: Exception) {
            check(grants.edit().putStringSet(key, previous).commit())
            sync()
            throw e
        }
        JSONObject().put("linked", enabled)
    }

    fun list(): JSONObject {
        val used = runCatching { SharedSources.dependencies(root).keys.map { it.fileName.toString() } }.getOrDefault(emptyList())

        val current = linked()
        val entries = JSONArray()
        if (Files.isDirectory(library, NOFOLLOW_LINKS)) Files.newDirectoryStream(library).use { paths ->
            for (source in paths.sorted()) {
                val name = source.fileName.toString()
                if (name.startsWith(".") || !Files.isDirectory(source, NOFOLLOW_LINKS)) continue
                entries.put(JSONObject().put("name", name).put("linked", name in current).put("used", name in used)
                    .put("path", "packages/$name"))
            }
        }
        return JSONObject().put("packages", entries)
    }

    fun create(name: String, version: String?, contents: Map<*, *>? = null, copy: String? = null): JSONObject {
        val destination = target(name)
        if (Files.exists(destination, NOFOLLOW_LINKS)) throw HostError("package_exists", "共享包已存在：$name")
        if (name == "launcher_sdk" || name == "flutter") throw HostError("invalid_package", "宿主包名不可用")
        Files.createDirectories(library)
        val stage = Files.createTempDirectory(library, ".create-")
        try {
            val source = stage.resolve(name)
            if (copy != null) {
                val origin = target(DartPackageSpec.name(copy))
                checkSource(origin, copy)
                Files.walk(origin).use { paths -> paths.forEach { file ->
                    require(!Files.isSymbolicLink(file))
                    val dest = source.resolve(origin.relativize(file))
                    if (Files.isDirectory(file)) Files.createDirectories(dest)
                    else if (file.fileName.toString().endsWith(".dart")) {
                        Files.write(dest, WorkspaceFiles.decode(Files.readAllBytes(file)).replace("package:$copy/", "package:$name/").toByteArray())
                    } else Files.copy(file, dest)
                } }
                Files.write(source.resolve("pubspec.yaml"), JSONObject(DartPackageSpec(source, false).fields).put("name", name).toString(2).toByteArray())
            } else if (version != null) PackageLibrary(context).checkout(WorkspaceFiles(stage), name, version, name)
            else {
                val lib = Files.createDirectories(source.resolve("lib"))
                Files.write(source.resolve("pubspec.yaml"),
                    "name: $name\nversion: 0.1.0\nenvironment:\n  sdk: '>=3.0.0 <4.0.0'\n".toByteArray())
                Files.write(lib.resolve("$name.dart"), "library $name;\n".toByteArray())
            }
            if (contents != null) {
                require(contents.size <= 512)
                for ((path, text) in contents) {
                    require(path is String && text is String && ".git" !in path.split('/'))
                    val file = WorkspaceFiles(source).resolve(path, false)
                    Files.createDirectories(file.parent)
                    Files.write(file, text.toByteArray())
                }
            }
            checkSource(source, name)
            Files.move(source, destination, ATOMIC_MOVE)
        } finally { SharedSources.deleteTree(stage) }
        return JSONObject().put("name", name).put("linked", false)
    }

    private fun checkSource(source: Path, name: String): DartPackageSpec {
        if (!Files.isDirectory(source, NOFOLLOW_LINKS)) throw HostError("package_missing", "找不到共享包：$name")
        val spec = DartPackageSpec(source, false)
        if (spec.name != name) throw HostError("invalid_package", "共享包名称与目录不符：$name")
        if (spec.nativeRequirement() != null) throw HostError("native_required", "原生插件不能作为共享源码包：$name")
        return spec
    }

    fun manage(method: String, args: Map<*, *>): JSONObject {
        if (method == "packages.shared") return list()
        val name = DartPackageSpec.name(args["name"])
        val source = target(name)
        if (method in setOf("sources.patch", "sources.snapshot") && !Files.isDirectory(source, NOFOLLOW_LINKS))
            throw HostError("package_missing", "找不到源码包")
        return when (method) {
            "packages.createShared" -> create(name, args["version"] as? String, args["files"] as? Map<*, *>)
            "sources.copy" -> create(DartPackageSpec.name(args["newName"]), null, copy = name)
            "sources.grant" -> grant(name, args["enabled"] as Boolean)
            "packages.removeShared" -> remove(name)
            "sources.snapshot" -> {
                val entries = JSONObject()
                var bytes = 0L
                Files.walk(source).use { paths -> paths.filter { Files.isRegularFile(it, NOFOLLOW_LINKS) }.sorted().forEach {
                    bytes += Files.size(it)
                    require(bytes <= 48L * 1024 * 1024)
                    entries.put(source.relativize(it).toString(), android.util.Base64.encodeToString(Files.readAllBytes(it), android.util.Base64.NO_WRAP))
                } }
                JSONObject().put("files", entries)
            }
            "sources.patch" -> {
                val workspace = dev.flutterlauncher.home.ProjectWorkspace(source, context.noBackupFilesDir.toPath().resolve("source-history/$name"))
                val edits = args["edits"] as List<*>
                for (row in edits) {
                    require(row is Map<*, *> && row["operation"] in listOf("write", "delete"))
                    val path = row["path"] as String
                    require(".git" !in path.split('/'))
                    if (path == "pubspec.yaml") {
                        val stage = Files.createTempDirectory(library, ".check-")
                        try {
                            Files.write(stage.resolve(path), (row["text"] as String).toByteArray())
                            checkSource(stage, name)
                        } finally { SharedSources.deleteTree(stage) }
                    }
                }
                JSONObject(workspace.history.apply(null, edits))
            }
            else -> throw HostError("unsupported", "未知源码包操作")
        }
    }

    /** Removal is a local UI operation. A live reference always wins. */
    fun remove(name: String): JSONObject {
        val source = target(name)
        if (grants.all.values.any { it is Set<*> && name in it })
            throw HostError("in_use", "请先在所有项目中解除编辑链接")
        val projects = library.parent.resolve("projects")
        if (Files.isDirectory(projects)) Files.walk(projects, 2).use { entries ->
            if (entries.anyMatch { it.parent?.parent == projects && Files.isRegularFile(it.resolve("pubspec.yaml")) &&
                runCatching { source in SharedSources.dependencies(it).values }.getOrDefault(false) })
                throw HostError("in_use", "请先移除项目对该包的依赖")
        }
        SharedSources.deleteTree(context.noBackupFilesDir.toPath().resolve("source-history/$name"))
        SharedSources.deleteTree(source)
        return JSONObject()
    }
}
