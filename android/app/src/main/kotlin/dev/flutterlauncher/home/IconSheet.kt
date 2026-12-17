package dev.flutterlauncher.home

import android.content.Context
import android.graphics.*
import android.graphics.drawable.AdaptiveIconDrawable
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Drawable
import android.os.Build
import android.os.Process
import android.os.UserHandle
import java.io.ByteArrayOutputStream

/** All tiles in the atlas use the same viewport, including adaptive icon insets. */
internal class IconSheet(private val pixels: Int) {
    private val tiles = mutableListOf<(Canvas) -> Unit>()
    private val icons = mutableListOf<Map<String, Int>>()

    fun missing() { icons.add(emptyMap()) }
    private fun viewport() = Rect(0, 0, pixels, pixels)

    private fun tile(image: Drawable, bounds: Rect): Int {
        val index = tiles.size
        tiles.add { canvas ->
            val previous = image.copyBounds()
            image.bounds = bounds
            try { image.draw(canvas) } finally { image.bounds = previous }
        }
        return index
    }

    fun flat(image: Drawable) { icons.add(mapOf("original" to tile(image, viewport()))) }

    fun layers(context: Context, source: Drawable, user: UserHandle) {
        val fields = mutableMapOf("original" to tile(source, viewport()))
        if (source is AdaptiveIconDrawable) {
            source.bounds = viewport()
            source.foreground?.let { fields["foreground"] = tile(it, it.copyBounds()) }
            source.background?.let { fields["background"] = tile(it, it.copyBounds()) }
            val mono = when {
                source is VectorArtwork -> source.monoLayer
                Build.VERSION.SDK_INT >= 33 -> source.monochrome
                else -> null
            }
            mono?.let {
                val bounds = if (source is VectorArtwork) source.foreground.copyBounds() else it.copyBounds()
                fields["monochrome"] = tile(it, bounds)
            }
            val mask = Path(source.iconMask)
            val white = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE }
            fields["mask"] = tiles.size
            tiles.add { canvas -> canvas.drawPath(mask, white) }
        }
        if (user != Process.myUserHandle()) {
            val transparent = Bitmap.createBitmap(pixels, pixels, Bitmap.Config.ARGB_8888)
            transparent.density = context.resources.displayMetrics.densityDpi
            val badge = context.packageManager.getUserBadgedIcon(BitmapDrawable(context.resources, transparent), user)
            fields["badge"] = tile(badge, viewport())
        }
        icons.add(fields)
    }

    fun encode(): Map<String, Any> {
        val columns = tiles.size.coerceIn(1, 8)
        val rows = ((tiles.size + columns - 1) / columns).coerceAtLeast(1)
        val stride = pixels + 2
        val atlas = Bitmap.createBitmap(columns * stride, rows * stride, Bitmap.Config.ARGB_8888)
        try {
            val canvas = Canvas(atlas)
            tiles.forEachIndexed { index, draw ->
                canvas.save()
                canvas.translate((index % columns * stride + 1).toFloat(), (index / columns * stride + 1).toFloat())
                canvas.clipRect(viewport())
                draw(canvas)
                canvas.restore()
            }
            val bytes = ByteArrayOutputStream()
            atlas.compress(Bitmap.CompressFormat.PNG, 100, bytes)
            return mapOf("png" to bytes.toByteArray(), "columns" to columns, "pixels" to pixels, "icons" to icons)
        } finally { atlas.recycle() }
    }
}
