package dev.flutterlauncher.home

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaMetadataRetriever
import android.os.Build
import android.os.ParcelFileDescriptor
import dev.flutterlauncher.contract.IRunner
import java.io.File

internal data class RenderItem(val name: String, val generation: String, val modified: Long, val bytes: Long) {
    val video get() = name.substringAfterLast('.').lowercase() in setOf("mp4", "webm", "m4v")
}

internal fun List<RenderItem>.cover(): RenderItem? =
    find { it.name == "cover.mp4" } ?: find { it.name == "cover.png" } ?: maxByOrNull { it.modified }

internal class ProjectRenders(private val context: Context, private val project: String) {
    private val builtinRoot get() = File(context.getExternalFilesDir(null) ?: context.filesDir, ProfileStore.BUILTIN).toPath()

    fun covers(): List<RenderItem> {
        val media = list(covers = true).filter { it.name.startsWith("cover/") }
        return media.sortedBy { it.name }.ifEmpty { listOfNotNull(list().cover()) }
    }

    fun list(covers: Boolean = false): List<RenderItem> {
        val result = if (project == ProfileStore.BUILTIN) RenderFiles.list(builtinRoot, covers)
            else DraftTransfer(context, project).metadata("project.renders", mapOf("covers" to covers))
        val rows = result.getJSONArray("items")
        return List(rows.length()) { i ->
            val row = rows.getJSONObject(i)
            RenderItem(row.getString("name"), result.optString("generation"), row.getLong("modified"), row.getLong("bytes"))
        }.sortedByDescending { it.modified }
    }

    fun delete(item: RenderItem) {
        if (project == ProfileStore.BUILTIN) {
            RenderFiles.delete(builtinRoot, item.name, item.modified, item.bytes)
        } else {
            val result = DraftTransfer(context, project).metadata("project.deleteRender", mapOf(
                "name" to item.name, "generation" to item.generation, "modified" to item.modified, "bytes" to item.bytes))
            check(result.getBoolean("deleted"))
        }
    }

    suspend fun open(item: RenderItem): ParcelFileDescriptor {
        if (project == ProfileStore.BUILTIN) return ParcelFileDescriptor.open(
            RenderFiles.path(builtinRoot, item.name).toFile(), ParcelFileDescriptor.MODE_READ_ONLY)
        return withRunner(context) { runner, _ ->
            runner.openRender(IRunner.PROTOCOL_VERSION, project, item.generation, item.name)
        }
    }

    suspend fun decode(item: RenderItem, edge: Int): Bitmap = open(item).use { fd ->
        if (item.video) {
            val retriever = MediaMetadataRetriever()
            try {
                retriever.setDataSource(fd.fileDescriptor)
                checkNotNull(if (Build.VERSION.SDK_INT >= 27)
                    retriever.getScaledFrameAtTime(-1L, MediaMetadataRetriever.OPTION_CLOSEST_SYNC, edge, edge)
                    else retriever.frameAtTime)
            } finally { retriever.release() }
        } else {
            val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFileDescriptor(fd.fileDescriptor, null, opts)
            require(opts.outWidth > 0 && opts.outHeight > 0)
            opts.inJustDecodeBounds = false
            opts.inSampleSize = 1
            while (maxOf(opts.outWidth, opts.outHeight) / opts.inSampleSize > edge) opts.inSampleSize *= 2
            checkNotNull(BitmapFactory.decodeFileDescriptor(fd.fileDescriptor, null, opts))
        }
    }
}
