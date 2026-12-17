package dev.flutterlauncher.home

import android.content.Context
import android.graphics.BitmapFactory
import android.net.Uri
import java.io.File
import java.io.IOException
import java.io.InputStream

class WallpaperAssets(private val context: Context) {
    private val directory = File(context.filesDir, "wallpapers")
    fun resolve(digest: String?): File? = if (digest != null && digest.matches(Regex("[0-9a-f]{64}"))) File(directory, digest).takeIf { it.isFile } else null
    @Throws(IOException::class) fun importPhoto(uri: Uri): String = context.contentResolver.openInputStream(uri)?.use { install(it, null) } ?: throw IOException("无法打开图片")
    @Throws(IOException::class) fun install(source: InputStream, expected: String?): String {
        ImportedFile.read(source, directory.toPath(), 100L * 1024 * 1024).use { file ->
            val info = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(file.stage.toString(), info)
            if (info.outWidth <= 0 || info.outHeight <= 0) throw IOException("无法解码图片")
            if (expected != null && expected != file.digest) throw IOException("备份中的壁纸摘要不匹配")
            file.publish()
            return file.digest
        }
    }
}
