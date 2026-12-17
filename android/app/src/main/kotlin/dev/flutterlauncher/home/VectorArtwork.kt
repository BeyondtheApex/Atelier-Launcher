package dev.flutterlauncher.home

import android.content.res.Resources
import android.graphics.*
import android.graphics.drawable.AdaptiveIconDrawable
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.Drawable
import androidx.core.graphics.PathParser
import kotlin.math.abs

internal class VectorArtwork private constructor(background: Drawable, foreground: Drawable, val monoLayer: Drawable?) :
    AdaptiveIconDrawable(background, foreground) {
    fun styled(resources: Resources, style: IconPacks.Style, size: Int): Drawable {
        val tint = style.tint
        val crop = style.crop
        if (tint == null && crop == "original") return this
        setBounds(0, 0, size, size)
        val bitmap = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        try {
            val canvas = Canvas(bitmap)
            if (tint != null) {
                val stencil = monoLayer ?: foreground
                stencil.bounds = foreground.bounds
                stencil.colorFilter = PorterDuffColorFilter(tint, PorterDuff.Mode.SRC_IN)
                stencil.draw(canvas)
            } else {
                background.draw(canvas)
                foreground.draw(canvas)
            }
            val mask = Path()
            if (crop == "original") mask.set(iconMask) else {
                val r = size * if (crop == "circle") .5f else .22f
                mask.addRoundRect(0f, 0f, size.toFloat(), size.toFloat(), r, r, Path.Direction.CW)
            }
            val result = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
            val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                shader = BitmapShader(bitmap, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP)
            }
            Canvas(result).drawPath(mask, paint)
            return BitmapDrawable(resources, result)
        } finally { bitmap.recycle() }
    }

    companion object {
        private data class Shape(val path: Path, val fill: Int)
        private val colors = Regex("#(?:[0-9a-fA-F]{6}|[0-9a-fA-F]{8})")
        private fun invalid(): Nothing = throw HostError("invalid_argument", "图标需要有效的 108×108 矢量图层、SVG 路径和颜色")

        @JvmStatic fun parse(value: Map<*, *>?): VectorArtwork {
            if (value == null || value.keys.any { it !in setOf("foreground", "background", "monochrome") }) invalid()
            val foreground = layer(value["foreground"])
            val background = if ("background" in value) layer(value["background"]) else ColorDrawable(0)
            val mono = if ("monochrome" in value) layer(value["monochrome"]) else null
            return VectorArtwork(background, foreground, mono)
        }

        private fun layer(raw: Any?): Drawable {
            if (raw !is List<*> || raw.size !in 1..64) invalid()
            val shapes = raw.map { item ->
                if (item !is Map<*, *> || item.keys.any { it !in setOf("d", "fill", "evenOdd") }) invalid()
                val data = item["d"] as? String ?: invalid()
                val color = item["fill"] as? String ?: invalid()
                if (data.length > 8192 || data.isBlank() || !colors.matches(color) ||
                    ("evenOdd" in item && item["evenOdd"] !is Boolean)) invalid()
                try {
                    val nodes = PathParser.createNodesFromPathData(data.trim())
                    if (nodes.firstOrNull()?.type?.uppercaseChar() != 'M') invalid()
                    for (node in nodes) {
                        val step = when (node.type.uppercaseChar()) {
                            'M', 'L', 'T' -> 2
                            'H', 'V' -> 1
                            'C' -> 6
                            'S', 'Q' -> 4
                            'A' -> 7
                            'Z' -> 0
                            else -> invalid()
                        }
                        val params = node.params
                        if (step == 0 && params.isNotEmpty() || step > 0 && (params.isEmpty() || params.size % step != 0) ||
                            params.any { !it.isFinite() || abs(it) > 100000f }) invalid()
                    }
                    val path = PathParser.createPathFromPathData(data.trim())
                    if (item["evenOdd"] == true) path.fillType = Path.FillType.EVEN_ODD
                    Shape(path, Color.parseColor(color))
                } catch (_: RuntimeException) { invalid() }
            }
            return object : Drawable() {
                private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
                private var opacityScale = 255
                override fun draw(canvas: Canvas) {
                    canvas.save()
                    canvas.translate(bounds.left.toFloat(), bounds.top.toFloat())
                    canvas.scale(bounds.width() / 108f, bounds.height() / 108f)
                    for (shape in shapes) {
                        paint.color = shape.fill
                        paint.alpha = Color.alpha(shape.fill) * opacityScale / 255
                        canvas.drawPath(shape.path, paint)
                    }
                    canvas.restore()
                }
                override fun setAlpha(alpha: Int) { opacityScale = alpha; invalidateSelf() }
                override fun setColorFilter(filter: ColorFilter?) { paint.colorFilter = filter; invalidateSelf() }
                override fun getOpacity() = PixelFormat.TRANSLUCENT
            }
        }
    }
}
