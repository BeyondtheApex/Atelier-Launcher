package dev.flutterlauncher.home

import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import android.os.ParcelFileDescriptor
import java.io.File

/** Send only the screen-sized crop. Unlink it immediately so closing the last descriptor erases it. */
internal fun previewPhoto(context: Context, uri: Uri): ParcelFileDescriptor {
    val renderer = WallpaperRenderer(context)
    val source = requireNotNull(context.contentResolver.openInputStream(uri)).use {
        ImportedFile.read(it, context.cacheDir.toPath(), 100L * 1024 * 1024)
    }
    val bitmap = source.use {
        renderer.render(WallpaperLayout.photo(it.digest), renderer.display(2048), it.stage.toFile())
    }
    try {
        val crop = File.createTempFile("preview-", ".jpg", context.cacheDir)
        try {
            crop.outputStream().use { check(bitmap.compress(Bitmap.CompressFormat.JPEG, 94, it)) }
            return ParcelFileDescriptor.open(crop, ParcelFileDescriptor.MODE_READ_ONLY)
        } finally {
            crop.delete()
        }
    } finally {
        bitmap.recycle()
    }
}
