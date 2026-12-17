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

    fun list(): JSONObject {
        val current = linked()
        val entries = JSONArray()
        if (Files.isDirectory(library, NOFOLLOW_LINKS)) Files.newDirectoryStream(library).use { paths ->
            for (source in paths.sorted()) {
                val name = source.fileName.toString()
                if (name.startsWith(".") || !Files.isDirectory(source, NOFOLLOW_LINKS)) continue
                entries.put(JSONObject().put("name", name).put("linked", name in current)
                    .put("path", "packages/$name"))
            }
        }
        return JSONObject().put("packages", entries)
    }

    fun create(name: String, version: String?): JSONObject {
        val destination = target(name)
        if (Files.exists(destination, NOFOLLOW_LINKS)) throw HostError("package_exists", "共享包已存在：$name")
        if (Files.exists(files.resolve("packages/$name", false), NOFOLLOW_LINKS))
            throw HostError("path_exists", "已有本地源码，不能覆盖：packages/$name")
        if (DartPackageSpec(root, false).name == name) throw HostError("invalid_package", "共享包不能与当前项目同名")
        Files.createDirectories(library)
        val stage = Files.createTempDirectory(library, ".create-")
        try {
            val source = stage.resolve(name)
            if (version != null) PackageLibrary(context).checkout(WorkspaceFiles(stage), name, version, name)
            else {
                val lib = Files.createDirectories(source.resolve("lib"))
                Files.write(source.resolve("pubspec.yaml"),
                    "name: $name\nversion: 0.1.0\nenvironment:\n  sdk: '>=3.0.0 <4.0.0'\n".toByteArray())
                Files.write(lib.resolve("$name.dart"), "library $name;\n".toByteArray())
            }
            checkSource(source, name)
            Files.move(source, destination, ATOMIC_MOVE)
        } finally { SharedSources.deleteTree(stage) }
        return JSONObject().put("name", name).put("path", "packages/$name")
    }

    private fun checkSource(source: Path, name: String): DartPackageSpec {
        if (!Files.isDirectory(source, NOFOLLOW_LINKS)) throw HostError("package_missing", "找不到共享包：$name")
        val spec = DartPackageSpec(source, false)
        if (spec.name != name) throw HostError("invalid_package", "共享包名称与目录不符：$name")
        if (spec.nativeRequirement() != null) throw HostError("native_required", "原生插件不能作为共享源码包：$name")
        return spec
    }

    /** Materialize only declared paths and the explicitly requested direct dependency. */
    fun prepare(requested: String?): JSONObject {
        val added = linkedSetOf<String>()
        val visited = mutableSetOf<Path>()
        fun visit(path: Path, name: String?, explicit: Boolean = false) {
            if (!visited.add(path)) return
            if (name != null && path == packages.resolve(name)) {
                val source = target(name)
                files.resolve("packages", true)
                if (!Files.exists(path, NOFOLLOW_LINKS)) {
                    checkSource(source, name)
                    Files.createDirectories(packages)
                    try { Files.createSymbolicLink(path, source) }
                    catch (failure: Exception) { throw HostError("link_failed", "无法创建共享包链接：$name · ${failure.message}") }
                    added.add(name)
                    if (!SharedSources.managed(root, path)) throw IOException("Invalid shared link")
                } else if (explicit && !SharedSources.managed(root, path)) {
                    throw HostError("path_exists", "已有本地源码，不能覆盖：packages/$name")
                }
            }
            val spec = if (name != null && SharedSources.managed(root, path)) checkSource(path.toRealPath(), name)
                else DartPackageSpec(path, false)
            fun descend(declarations: Any?) {
                for ((key, value) in DartPackageSpec.mapping(declarations)) {
                    val relative = (value as? Map<*, *>)?.get("path") as? String ?: continue
                    val child = path.resolve(relative).normalize()
                    if (!child.startsWith(root) || child == root) throw HostError("invalid_scope", "依赖路径越出工作副本：$key")
                    files.resolve(root.relativize(child).toString(), false)
                    visit(child, DartPackageSpec.name(key))
                }
            }
            descend(spec.fields["dependencies"])
            if (path == root) {
                descend(spec.fields["dev_dependencies"])
                descend(spec.fields["dependency_overrides"])
            }
        }
        try {
            if (requested != null) visit(packages.resolve(DartPackageSpec.name(requested)), requested, true)
            visit(root, null)
            return JSONObject().put("added", JSONArray(added))
        } catch (failure: Exception) {
            added.forEach { Files.deleteIfExists(packages.resolve(it)) }
            throw failure
        }
    }

    fun copyLinks(staged: Path) {
        for (name in linked()) {
            val frozen = staged.resolve("packages/$name")
            val source = target(name)
            if (!Files.isDirectory(frozen, NOFOLLOW_LINKS) ||
                ProjectPackageLock.digest(frozen) != ProjectPackageLock.digest(source))
                throw HostError("revision_conflict", "共享包在复制期间发生变化，请重试：$name")
            SharedSources.deleteTree(frozen)
            Files.createSymbolicLink(frozen, source)
        }
    }

    fun restoreLinks() {
        // Restoring a dependency edit also restores its package graph. Never replace local sources.
        val graph = root.resolve(".dart_tool/package_config.json")
        if (!Files.isRegularFile(graph)) return
        val rows = JSONObject(WorkspaceFiles.decode(WorkspaceFiles.bytes(graph) ?: return)).getJSONArray("packages")
        val retained = mutableSetOf<String>()
        for (index in 0 until rows.length()) {
            val row = rows.getJSONObject(index)
            val name = DartPackageSpec.name(row.getString("name"))
            if (row.getString("rootUri").trimEnd('/') == "../packages/$name") {
                retained.add(name)
                val link = files.resolve("packages/$name", false)
                if (!Files.exists(link, NOFOLLOW_LINKS) && Files.isDirectory(target(name), NOFOLLOW_LINKS)) {
                    Files.createDirectories(packages)
                    Files.createSymbolicLink(link, target(name))
                }
            }
        }
        for (name in linked() - retained) Files.delete(packages.resolve(name))
    }

    fun prune(only: Set<String>? = null): JSONObject {
        val links = linked()
        if (links.isEmpty()) return JSONObject()
        val graph = if (only == null) ProjectPackageLock.verifyInputs(root) else emptyMap()
        for (name in links) {
            val link = packages.resolve(name)
            if ((only == null || name in only) && graph[name] != link) Files.delete(link)
        }
        return JSONObject()
    }

    /** Removal is a local UI operation. A live reference always wins. */
    fun remove(name: String): JSONObject {
        val source = target(name)
        Files.walk(root.parent.parent, 4).use { paths ->
            if (paths.anyMatch { Files.isSymbolicLink(it) && Files.readSymbolicLink(it) == source })
                throw HostError("in_use", "请先在所有项目中移除此共享依赖")
        }
        SharedSources.deleteTree(source)
        return JSONObject()
    }
}
