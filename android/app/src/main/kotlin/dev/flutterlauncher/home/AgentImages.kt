package dev.flutterlauncher.home

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.util.Base64
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.UUID
import org.json.JSONArray
import org.json.JSONObject

internal data class AgentAttachment(val id: String, val background: String = "")

// Keep single-image requests, drafts and archives readable without a database migration.
internal object AgentAttachments {
    fun read(data: JSONObject): List<AgentAttachment> {
        fun photo(item: JSONObject) = AgentAttachment(item.getString("image"),
            item.optString("background").takeIf { it == "system" || it == "sample" }.orEmpty())
        val items = data.optJSONArray("attachments")
            ?: return if (data.optString("image").isEmpty()) emptyList() else listOf(photo(data))
        require(!data.has("image"))
        return List(items.length()) { photo(items.getJSONObject(it)) }
    }

    fun put(data: JSONObject, photos: List<AgentAttachment>): JSONObject {
        fun add(target: JSONObject, photo: AgentAttachment) {
            target.put("image", photo.id)
            if (photo.background.isNotEmpty()) target.put("background", photo.background)
        }
        if (photos.size == 1) add(data, photos.single())
        else if (photos.isNotEmpty()) data.put("attachments", JSONArray().apply {
            photos.forEach { put(JSONObject().apply { add(this, it) }) }
        })
        return data
    }

    // turns.image holds only the ordered file IDs. Frame labels live in user events.
    fun encode(photos: List<AgentAttachment>) = when (photos.size) {
        0 -> ""
        1 -> photos.single().id
        else -> JSONArray(photos.map { it.id }).toString()
    }

    fun ids(stored: String): List<String> = when {
        stored.isEmpty() -> emptyList()
        stored.startsWith("[") -> AgentStore.strings(JSONArray(stored))
        else -> listOf(stored)
    }
}

internal object AgentImages {
    private val valid = Regex("[a-f0-9-]{36}\\.(png|jpg)")
    fun file(context: Context, project: String, id: String): File {
        if (project != ProfileStore.BUILTIN) UUID.fromString(project)
        if (!valid.matches(id)) throw HostError("invalid_argument", context.getString(R.string.agent_image_invalid))
        return File(context.noBackupFilesDir, "agent-images/$project/$id")
    }
    fun keepFrame(context: Context, project: String, frame: File): String {
        if (frame.length() > 4L * 1024 * 1024) throw HostError("too_large", context.getString(R.string.agent_image_large))
        val id = UUID.randomUUID().toString() + ".png"
        val out = file(context, project, id)
        Files.createDirectories(out.parentFile!!.toPath())
        try { Files.copy(frame.toPath(), out.toPath()) } catch (e: IOException) { out.delete(); throw e }
        return id
    }
    fun importUri(context: Context, project: String, uri: Uri): String {
        fun invalid(): Nothing = throw IOException(context.getString(R.string.agent_image_invalid))
        if (uri.scheme != "content") invalid()
        val temp = File.createTempFile("picked-", ".img", context.cacheDir)
        try {
            val source = context.contentResolver.openInputStream(uri) ?: invalid()
            source.use { input -> temp.outputStream().use { output ->
                val buffer = ByteArray(32768)
                var total = 0L
                while (true) {
                    val n = input.read(buffer)
                    if (n < 0) break
                    total += n
                    if (total > 32L * 1024 * 1024) throw IOException(context.getString(R.string.agent_image_large))
                    output.write(buffer,0,n)
                }
            } }
            val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(temp.path,options)
            if (options.outWidth <= 0 || options.outHeight <= 0) invalid()
            options.inJustDecodeBounds = false
            options.inSampleSize = 1
            while (maxOf(options.outWidth,options.outHeight) / options.inSampleSize > 2400) options.inSampleSize *= 2
            val bitmap = BitmapFactory.decodeFile(temp.path,options) ?: invalid()
            try {
                val matrix = WallpaperRenderer.orientation(temp)
                val scale = minOf(1f,1600f/maxOf(bitmap.width,bitmap.height))
                matrix.postScale(scale,scale)
                val result = Bitmap.createBitmap(bitmap,0,0,bitmap.width,bitmap.height,matrix,true)
                try { temp.outputStream().use { if (!result.compress(Bitmap.CompressFormat.JPEG,92,it)) invalid() } }
                finally { if (result !== bitmap) result.recycle() }
            } finally { bitmap.recycle() }
            val id = UUID.randomUUID().toString() + ".jpg"
            val out = file(context,project,id)
            Files.createDirectories(out.parentFile!!.toPath())
            Files.move(temp.toPath(),out.toPath(),StandardCopyOption.REPLACE_EXISTING)
            return id
        } finally { temp.delete() }
    }
    fun dataUrl(context: Context, project: String, id: String): String {
        val bytes = file(context,project,id).inputStream().use { ModelInput.read(context,it,4*1024*1024) }
        val type = if (id.endsWith(".png")) "png" else "jpeg"
        return "data:image/$type;base64," + Base64.encodeToString(bytes,Base64.NO_WRAP)
    }
}
