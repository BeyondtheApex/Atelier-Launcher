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
