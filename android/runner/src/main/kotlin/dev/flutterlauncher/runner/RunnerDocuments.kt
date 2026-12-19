package dev.flutterlauncher.runner

import java.io.FileNotFoundException
import java.io.IOException
import java.nio.file.FileAlreadyExistsException
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.attribute.BasicFileAttributes

/** Document IDs use relative paths under a single canonical runner data directory. */
internal class RunnerDocuments(val root: Path, private val changed: (Path) -> Unit) {
    companion object { const val ROOT = "data" }

    fun id(path: Path) = if (path == root) ROOT else "$ROOT/${root.relativize(path).joinToString("/")}"

    private fun child(parent: Path, name: String): Path {
        if (name.isEmpty() || name == "." || name == ".." || '/' in name || '\\' in name || '\u0000' in name)
            throw FileNotFoundException("Invalid name")
        val path = parent.resolve(name)
        if (Files.isSymbolicLink(path)) throw FileNotFoundException("Symbolic link")
        return path
    }

    fun resolve(documentId: String): Path {
        if (documentId == ROOT) return root
        if (!documentId.startsWith("$ROOT/")) throw FileNotFoundException("Unknown root")
        val path = documentId.substring(ROOT.length + 1).split('/').fold(root, ::child)
        if (!Files.isRegularFile(path, NOFOLLOW_LINKS) && !Files.isDirectory(path, NOFOLLOW_LINKS))
            throw FileNotFoundException("Document unavailable")
        return path
    }

    fun isChildDocument(parentDocumentId: String, documentId: String): Boolean = try {
        val parent = resolve(parentDocumentId)
        val path = resolve(documentId)
        parent != path && path.startsWith(parent)
    } catch (_: FileNotFoundException) { false }

    fun createDocument(parentDocumentId: String, dir: Boolean, displayName: String): String {
        val parent = resolve(parentDocumentId)
        val dot = if (dir) -1 else displayName.lastIndexOf('.')
        val stem = if (dot > 0) displayName.substring(0, dot) else displayName
        val suffix = displayName.substring(stem.length)
        for (n in 0..9999) {
            val path = child(parent, if (n == 0) displayName else "$stem ($n)$suffix")
            try {
                if (dir) Files.createDirectory(path) else Files.createFile(path)
            } catch (_: FileAlreadyExistsException) { continue }
            changed(path)
            return id(path)
        }
        throw FileNotFoundException("No free name")
    }

    private fun mutable(documentId: String) = resolve(documentId).also {
        if (it == root) throw FileNotFoundException("Cannot modify the root")
    }

    private fun relocate(source: Path, target: Path): String {
        if (source == target) return id(source)
        if (target.startsWith(source)) throw FileNotFoundException("Cannot move into itself")
        Files.move(source, target)
        changed(source)
        changed(target)
        return id(target)
    }

    fun renameDocument(documentId: String, displayName: String): String {
        val source = mutable(documentId)
        return relocate(source, child(source.parent, displayName))
    }

    fun moveDocument(sourceDocumentId: String, sourceParentDocumentId: String, targetParentDocumentId: String): String {
        val source = mutable(sourceDocumentId)
        if (source.parent != resolve(sourceParentDocumentId)) throw FileNotFoundException("Wrong parent")
        return relocate(source, child(resolve(targetParentDocumentId), source.fileName.toString()))
    }

    fun deleteDocument(documentId: String) {
        val path = mutable(documentId)
        // Never follow linked packages when removing a project directory.
        Files.walkFileTree(path, object : SimpleFileVisitor<Path>() {
            override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                Files.delete(file)
                return FileVisitResult.CONTINUE
            }
            override fun postVisitDirectory(dir: Path, exc: IOException?): FileVisitResult {
                if (exc != null) throw exc
                Files.delete(dir)
                return FileVisitResult.CONTINUE
            }
        })
        changed(path)
    }
}
