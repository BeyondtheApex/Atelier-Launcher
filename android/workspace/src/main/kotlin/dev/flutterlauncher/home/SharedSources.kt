package dev.flutterlauncher.home

import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.util.UUID
import java.util.stream.Stream

/** Only a live Runner generation may link packages/<name> to the matching shared source. */
object SharedSources {
    const val LIBRARY = "shared-dart"
    const val DIRECTORY = "packages"

    private val dartFile = Regex("(?:packages/[a-z_][a-z0-9_]*/)?lib/.+[.]dart")
    fun editableDart(name: String) = dartFile.matches(name) && name.split('/').none { it == ".." || it == "." || it.isEmpty() }

    fun target(root: Path, name: String): Path {
        fun uuid(path: Path): Boolean = runCatching {
            UUID.fromString(path.fileName.toString()).toString() == path.fileName.toString()
        }.getOrDefault(false)
        if (root.fileName.toString().matches(Regex("builtin-source-[0-9]+")) && root.parent.fileName.toString() == "cache")
            return root.parent.parent.resolve("files").resolve(LIBRARY).resolve(DartPackageSpec.name(name))
        if (!uuid(root) || !uuid(root.parent) || root.parent.parent.fileName.toString() != "projects")
            throw IOException("Shared links require a live Runner project")
        return root.parent.parent.parent.resolve(LIBRARY).resolve(DartPackageSpec.name(name))
    }

    fun managed(root: Path, link: Path): Boolean {
        if (link.parent != root.resolve(DIRECTORY) || !Files.isSymbolicLink(link)) return false
        val expected = target(root, link.fileName.toString())
        return Files.readSymbolicLink(link) == expected &&
            Files.isDirectory(expected, NOFOLLOW_LINKS) && expected.toRealPath() == expected
    }

    fun directory(root: Path, path: Path) = Files.isDirectory(path, NOFOLLOW_LINKS) || managed(root, path)

    /** Keep logical names in package_config, file cursors and snapshots. Never follow child links. */
    fun walk(root: Path): Stream<Path> = Files.walk(root).flatMap { entry ->
        if (!Files.isSymbolicLink(entry)) Stream.of(entry)
        else {
            if (!managed(root, entry)) throw IOException("Unsupported workspace link: $entry")
            val target = Files.readSymbolicLink(entry)
            Files.walk(target).skip(1).map { file ->
                if (Files.isSymbolicLink(file)) throw IOException("Nested package link: $file")
                entry.resolve(target.relativize(file))
            }
        }
    }

    /** Build and export see declared package contents, independent of editable mounts. */
    data class Input(val logical: Path, val source: Path)

    fun dependencies(root: Path, requested: String? = null): Map<Path, Path> {
        val result = linkedMapOf<Path, Path>()
        val visited = hashSetOf<Path>()
        val packages = root.resolve(DIRECTORY)
        fun visit(path: Path, name: String?) {
            if (!visited.add(path)) return
            val shared = name != null && path == packages.resolve(name) &&
                (!Files.exists(path, NOFOLLOW_LINKS) || managed(root, path))
            val actual = if (shared) target(root, requireNotNull(name)) else {
                val owner = result.keys.firstOrNull { path.startsWith(it) }
                if (owner == null) WorkspaceFiles(root).resolve(root.relativize(path).toString(), true)
                else WorkspaceFiles(result.getValue(owner)).resolve(owner.relativize(path).toString(), true)
            }
            if (!Files.isRegularFile(actual.resolve("pubspec.yaml"), NOFOLLOW_LINKS)) return
            val spec = DartPackageSpec(actual, false)
            if (shared) {
                if (spec.name != name || spec.nativeRequirement() != null || actual.toRealPath() != actual)
                    throw HostError("invalid_package", "共享包不可用：$name")
                result[path] = actual
            }
            fun descend(value: Any?) {
                for ((key, dep) in DartPackageSpec.mapping(value)) {
                    val relative = (dep as? Map<*, *>)?.get("path") as? String ?: continue
                    val child = path.resolve(relative).normalize()
                    if (!child.startsWith(root) || child == root) throw HostError("invalid_scope", "依赖路径越出工作副本：$key")
                    visit(child, DartPackageSpec.name(key))
                }
            }
            descend(spec.fields["dependencies"])
            if (path == root) {
                descend(spec.fields["dev_dependencies"])
                descend(spec.fields["dependency_overrides"])
                val override = root.resolve("pubspec_overrides.yaml")
                if (Files.isRegularFile(override, NOFOLLOW_LINKS)) descend(DartPackageSpec.readYaml(override)["dependency_overrides"])
            }
        }
        visit(root, null)
        if (requested != null) visit(packages.resolve(DartPackageSpec.name(requested)), requested)
        return result
    }

    fun inputs(root: Path, requested: String? = null): Stream<Input> {
        val live = root.parent?.parent?.fileName?.toString() == "projects" &&
            runCatching { UUID.fromString(root.fileName.toString()) }.isSuccess
        if (!live) return walk(root).map { Input(it, it) }
        val declared = dependencies(root, requested)
        val local = Files.walk(root).filter {
            if (!Files.isSymbolicLink(it)) true else {
                if (!managed(root, it)) throw IOException("Unsupported workspace link: $it")
                false
            }
        }.map { Input(it, it) }
        val sources = declared.entries.stream().flatMap { (logical, actual) ->
            Files.walk(actual).map { file ->
                if (Files.isSymbolicLink(file)) throw IOException("Nested package link: $file")
                Input(logical.resolve(actual.relativize(file)), file)
            }
        }
        return Stream.concat(local, sources)
    }

    fun requireLinkedEdits(files: WorkspaceFiles, edits: List<*>) {
        fun checkPath(value: Any?) {
            val path = files.resolve(value as? String ?: throw HostError("invalid_path", "缺少路径"), false)
            val relative = files.root.relativize(path)
            if (relative.nameCount < 3 || !managed(files.root, files.root.resolve(relative.subpath(0, 2))))
                throw HostError("read_only", "内置桌面只允许修改已授权的源码包")
        }
        for (row in edits) {
            require(row is Map<*, *>)
            checkPath(row["path"])
            if (row.containsKey("destination")) checkPath(row["destination"])
        }
    }

    fun contained(root: Path, path: Path): Path {
        val logical = path.normalize()
        val actual = logical.toRealPath()
        // Android may return /data/user/0 for cacheDir and /data/data for its canonical path.
        if (actual.startsWith(root)) return actual
        if (!logical.startsWith(root)) throw IOException("Path outside project: $path")
        val relative = root.relativize(logical)
        if (relative.nameCount >= 2) {
            val link = root.resolve(relative.subpath(0, 2))
            if (managed(root, link) && actual == Files.readSymbolicLink(link).resolve(link.relativize(logical)))
                return logical
        }
        throw IOException("Unsupported workspace link: $path")
    }

    /** File.deleteRecursively follows directory symlinks. Retiring a draft must only unlink them. */
    fun deleteTree(root: Path) {
        if (Files.exists(root, NOFOLLOW_LINKS)) Files.walk(root).use { paths ->
            paths.sorted(Comparator.reverseOrder()).forEach { Files.delete(it) }
        }
    }
}
