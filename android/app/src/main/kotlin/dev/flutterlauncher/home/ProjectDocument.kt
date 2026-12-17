package dev.flutterlauncher.home

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.CancellationSignal
import android.os.ParcelFileDescriptor
import org.json.JSONObject
import java.io.IOException
import java.nio.file.Files

internal data class ProjectDocument(val project: String, val sources: Boolean, val build: String?, val session: String?) {
    fun destination(): Intent {
        if (build != null && session != null) throw HostError("invalid_argument", "请选择构建日志或预览诊断")
        val title = when {
            sources -> "$project.zip"
            build != null -> "$build.log"
            else -> "$project-diagnostics.jsonl"
        }
        return Intent(Intent.ACTION_CREATE_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE)
            .setType(if (sources) "application/zip" else "text/plain").putExtra(Intent.EXTRA_TITLE, title)
    }

    private fun writeSourceArchive(context: Context, uri: Uri, cancel: CancellationSignal?) {
        val snapshot = Files.createTempFile(Files.createDirectories(ProjectWorkspace.projects(context)), ".import-export-", ".zip")
        try {
            DraftTransfer(context, project).export(snapshot)
            Files.newInputStream(snapshot).use { input ->
                Files.delete(snapshot)
                writeSelected(context, uri, cancel) { output -> input.copyTo(output, 65536) }
            }
        } finally {
            Files.deleteIfExists(snapshot)
        }
    }

    @Throws(IOException::class)
    fun write(context: Context, uri: Uri, cancel: CancellationSignal? = null) {
        cancel?.throwIfCanceled()
        if (sources) {
            writeSourceArchive(context, uri, cancel)
            return
        }
        writeSelected(context, uri, cancel) { output ->
            if (build != null) {
                ProjectLogs(context, project).export(build, output)
                return@writeSelected
            }
            PreviewDiagnostics(context).use { log ->
                val ceiling = log.latest(project)
                var cursor = 0L
                val writer = output.bufferedWriter(Charsets.UTF_8)
                pages@ while (cursor < ceiling) {
                    cancel?.throwIfCanceled()
                    val page = log.read(project, session, cursor, 64)
                    for (row in page["items"] as List<*>) {
                        val event = row as Map<*, *>
                        if ((event["id"] as Number).toLong() > ceiling) break@pages
                        writer.write(JSONObject(event).toString())
                        writer.newLine()
                    }
                    cursor = (page["cursor"] as Number).toLong()
                    if (page["more"] != true) break
                }
                writer.flush()
            }
        }
    }

    private inline fun writeSelected(context: Context, uri: Uri, cancel: CancellationSignal?,
                                     write: (java.io.OutputStream) -> Unit) {
        cancel?.throwIfCanceled()
        val fd = context.contentResolver.openFileDescriptor(uri, "wt", cancel) ?: throw IOException("无法创建导出文件")
        ParcelFileDescriptor.AutoCloseOutputStream(fd).use { output ->
            cancel?.setOnCancelListener { runCatching { fd.closeWithError("cancelled") } }
            try {
                write(output)
                cancel?.throwIfCanceled()
            } catch (failure: Exception) {
                runCatching { fd.closeWithError("export_failed") }
                throw failure
            } finally { cancel?.setOnCancelListener(null) }
        }
    }
}
