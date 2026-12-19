package dev.flutterlauncher.runner

import android.database.MatrixCursor
import android.os.CancellationSignal
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import android.provider.DocumentsContract.Root
import android.provider.DocumentsProvider
import android.webkit.MimeTypeMap
import java.io.FileNotFoundException
import dev.flutterlauncher.runner.RunnerDocuments.Companion.ROOT
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.attribute.BasicFileAttributes

/** The system picker grants individual documents or subtrees of the runner's own data directory. */
class RunnerDocumentsProvider : DocumentsProvider() {
    private val app get() = checkNotNull(context)
    private val authority get() = app.packageName + ".documents"
    private lateinit var files: RunnerDocuments
    private val main by lazy { Handler(Looper.getMainLooper()) }

    override fun onCreate(): Boolean {
        files = RunnerDocuments(app.dataDir.toPath().toRealPath(), ::changed)
        return true
    }

    override fun queryRoots(projection: Array<out String>?): MatrixCursor {
        val cursor = MatrixCursor(projection ?: rootColumns)
        cursor.newRow()
            .add(Root.COLUMN_ROOT_ID, ROOT)
            .add(Root.COLUMN_DOCUMENT_ID, ROOT)
            .add(Root.COLUMN_TITLE, app.getString(R.string.app_name))
            .add(Root.COLUMN_ICON, R.drawable.runner_folder)
            .add(Root.COLUMN_FLAGS, Root.FLAG_LOCAL_ONLY or Root.FLAG_SUPPORTS_CREATE or Root.FLAG_SUPPORTS_IS_CHILD)
            .add(Root.COLUMN_MIME_TYPES, "*/*")
            .add(Root.COLUMN_AVAILABLE_BYTES, files.root.toFile().usableSpace)
        return cursor
    }

    private fun add(cursor: MatrixCursor, path: Path) {
        val info = Files.readAttributes(path, BasicFileAttributes::class.java, NOFOLLOW_LINKS)
        if (!info.isDirectory && !info.isRegularFile) return
        val name = if (path == files.root) app.getString(R.string.app_name) else path.fileName.toString()
        val extension = name.substringAfterLast('.', "").lowercase()
        val mime = if (info.isDirectory) Document.MIME_TYPE_DIR else
            MimeTypeMap.getSingleton().getMimeTypeFromExtension(extension) ?: when (extension) {
                "dart", "yaml", "yml", "lock", "md", "log" -> "text/plain"
                else -> "application/octet-stream"
            }
        var flags = if (path != files.root && Files.isWritable(path.parent))
            Document.FLAG_SUPPORTS_DELETE or Document.FLAG_SUPPORTS_RENAME or Document.FLAG_SUPPORTS_MOVE else 0
        if (Files.isWritable(path)) flags = flags or
            (if (info.isDirectory) Document.FLAG_DIR_SUPPORTS_CREATE else Document.FLAG_SUPPORTS_WRITE)
        cursor.newRow()
            .add(Document.COLUMN_DOCUMENT_ID, files.id(path))
            .add(Document.COLUMN_DISPLAY_NAME, name)
            .add(Document.COLUMN_MIME_TYPE, mime)
            .add(Document.COLUMN_FLAGS, flags)
            .add(Document.COLUMN_SIZE, if (info.isDirectory) null else info.size())
            .add(Document.COLUMN_LAST_MODIFIED, info.lastModifiedTime().toMillis())
    }

    private fun uri(path: Path) = DocumentsContract.buildDocumentUri(authority, files.id(path))
    private fun children(path: Path) = DocumentsContract.buildChildDocumentsUri(authority, files.id(path))

    override fun queryDocument(documentId: String, projection: Array<out String>?): MatrixCursor {
        val path = files.resolve(documentId)
        return MatrixCursor(projection ?: documentColumns).also {
            add(it, path)
            it.setNotificationUri(app.contentResolver, uri(path))
        }
    }

    override fun queryChildDocuments(parentDocumentId: String, projection: Array<out String>?, sortOrder: String?): MatrixCursor {
        val parent = files.resolve(parentDocumentId)
        val cursor = MatrixCursor(projection ?: documentColumns)
        cursor.setNotificationUri(app.contentResolver, children(parent))
        Files.newDirectoryStream(parent).use { paths ->
            for (path in paths) {
                try { add(cursor, path) }
                catch (_: java.nio.file.NoSuchFileException) { /* A build or cache cleanup removed this entry. */ }
            }
        }
        return cursor
    }

    private fun changed(path: Path) {
        app.contentResolver.notifyChange(uri(path), null)
        app.contentResolver.notifyChange(children(path.parent), null)
    }

    override fun openDocument(documentId: String, mode: String, signal: CancellationSignal?): ParcelFileDescriptor {
        signal?.throwIfCanceled()
        val path = files.resolve(documentId)
        if (!Files.isRegularFile(path, NOFOLLOW_LINKS)) throw FileNotFoundException("Expected a file")
        val flags = ParcelFileDescriptor.parseMode(mode) and ParcelFileDescriptor.MODE_CREATE.inv()
        return if (mode == "r") ParcelFileDescriptor.open(path.toFile(), flags)
        else ParcelFileDescriptor.open(path.toFile(), flags, main) { changed(path) }
    }

    override fun isChildDocument(parentDocumentId: String, documentId: String) =
        files.isChildDocument(parentDocumentId, documentId)

    override fun createDocument(parentDocumentId: String, mimeType: String, displayName: String) =
        files.createDocument(parentDocumentId, mimeType == Document.MIME_TYPE_DIR, displayName)

    override fun renameDocument(documentId: String, displayName: String) =
        files.renameDocument(documentId, displayName)

    override fun moveDocument(sourceDocumentId: String, sourceParentDocumentId: String, targetParentDocumentId: String) =
        files.moveDocument(sourceDocumentId, sourceParentDocumentId, targetParentDocumentId)

    override fun deleteDocument(documentId: String) = files.deleteDocument(documentId)

    private companion object {
        val rootColumns = arrayOf(Root.COLUMN_ROOT_ID, Root.COLUMN_DOCUMENT_ID, Root.COLUMN_TITLE,
            Root.COLUMN_ICON, Root.COLUMN_FLAGS, Root.COLUMN_MIME_TYPES, Root.COLUMN_AVAILABLE_BYTES)
        val documentColumns = arrayOf(Document.COLUMN_DOCUMENT_ID, Document.COLUMN_DISPLAY_NAME, Document.COLUMN_MIME_TYPE,
            Document.COLUMN_FLAGS, Document.COLUMN_SIZE, Document.COLUMN_LAST_MODIFIED)
    }
}
