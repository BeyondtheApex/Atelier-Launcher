package dev.flutterlauncher.home

import android.content.Context
import android.graphics.*
import androidx.exifinterface.media.ExifInterface
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import kotlin.math.roundToInt

internal class WallpaperRenderer(private val context: Context) {
    @JvmField val assets = WallpaperAssets(context)

    fun display(maxEdge: Int): Point {
        val metrics = context.resources.displayMetrics
        val width = metrics.widthPixels.coerceAtLeast(1)
        val height = metrics.heightPixels.coerceAtLeast(1)
        val scale = minOf(1.0, maxEdge.toDouble() / maxOf(width, height))
        return Point((width * scale).roundToInt().coerceAtLeast(1), (height * scale).roundToInt().coerceAtLeast(1))
    }

    @Throws(IOException::class)
    fun cachedPhoto(layout: WallpaperLayout): File {
        if (assets.resolve(layout.asset()) == null) throw IOException("壁纸原图缺失")
        val size = display(3072)
        val directory = Files.createDirectories(context.cacheDir.toPath().resolve(CACHE))
        val key = "exif2_${layout.asset()}_${size.x}x${size.y}_${layout.x()}_${layout.y()}_${layout.zoom()}_${layout.shade()}.jpg"
        val file = directory.resolve(key)
        if (Files.isRegularFile(file)) return file.toFile()
        val temporary = Files.createTempFile(directory, "render-", ".tmp")
        try {
            val bitmap = render(layout, size)
            try {
                Files.newOutputStream(temporary).use {
                    if (!bitmap.compress(Bitmap.CompressFormat.JPEG, 94, it)) throw IOException("写入壁纸缓存失败")
                }
            } finally {
                bitmap.recycle()
            }
            Files.move(temporary, file, ATOMIC_MOVE, REPLACE_EXISTING)
            val crops = directory.toFile().listFiles { _, name -> name.endsWith(".jpg") }.orEmpty()
            crops.sortedBy(File::lastModified).take((crops.size - 12).coerceAtLeast(0))
                .filter { it.toPath() != file }.forEach { it.delete() }
            return file.toFile()
        } finally {
            Files.deleteIfExists(temporary)
        }
    }

    @Throws(IOException::class)
    fun render(layout: WallpaperLayout, size: Point): Bitmap = render(layout, size, null)

    fun render(layout: WallpaperLayout, size: Point, source: File?): Bitmap {
        if (layout.mode() == "system") throw HostError("system_mode", "请选择本地图或独立渐变")
        val bitmap = Bitmap.createBitmap(size.x, size.y, Bitmap.Config.ARGB_8888)
        try {
            val canvas = Canvas(bitmap)
            val paint = Paint(Paint.FILTER_BITMAP_FLAG or Paint.DITHER_FLAG)
            if (layout.mode() == "gradient") {
                val colors = intArrayOf(0xff354c44.toInt(), 0xff243a34.toInt(), 0xff132724.toInt())
                paint.shader = LinearGradient(0f, 0f, size.x.toFloat(), size.y.toFloat(), colors, null, Shader.TileMode.CLAMP)
                canvas.drawRect(0f, 0f, size.x.toFloat(), size.y.toFloat(), paint)
            } else {
                val file = source ?: assets.resolve(layout.asset()) ?: throw IOException("壁纸原图缺失")
                drawPhoto(canvas, paint, file, size, layout)
                canvas.drawColor(Color.argb((255 * layout.shade()).roundToInt(), 0, 0, 0))
            }
            return bitmap
        } catch (failure: Exception) {
            bitmap.recycle()
            throw failure
        }
    }

    private fun drawPhoto(canvas: Canvas, paint: Paint, file: File, size: Point, layout: WallpaperLayout) {
        val decoder = BitmapRegionDecoder.newInstance(file.path, false) ?: throw IOException("无法打开壁纸图像")
        try {
            val upright = orientation(file)
            val image = RectF(0f, 0f, decoder.width.toFloat(), decoder.height.toFloat())
            upright.mapRect(image)
            upright.postTranslate(-image.left, -image.top)
            val scale = (layout.zoom() * maxOf(size.x / image.width(), size.y / image.height())).toFloat()
            val width = size.x / scale
            val height = size.y / scale
            fun origin(focus: Double, length: Float, visible: Float) =
                maxOf(0.0, minOf((length - visible).toDouble(), length * focus - visible / 2)).toFloat()
            val left = origin(layout.x(), image.width(), width)
            val top = origin(layout.y(), image.height(), height)
            val window = RectF(left, top, left + width, top + height)
            val inverse = Matrix()
            upright.invert(inverse)
            inverse.mapRect(window)
            val region = Rect()
            window.roundOut(region)
            if (!region.intersect(0, 0, decoder.width, decoder.height)) throw IOException("壁纸裁切范围为空")
            val options = BitmapFactory.Options().apply {
                inSampleSize = 1
                while (inSampleSize <= 1 / (scale * 2)) inSampleSize *= 2
            }
            val sample = decoder.decodeRegion(region, options) ?: throw IOException("壁纸图像损坏")
            try {
                canvas.drawColor(Color.BLACK)
                canvas.scale(scale, scale)
                canvas.translate(-left, -top)
                canvas.concat(upright)
                canvas.drawBitmap(sample, null, RectF(region), paint)
            } finally {
                sample.recycle()
            }
        } finally {
            decoder.recycle()
        }
    }

    companion object {
        const val CACHE = "wallpaper-crops-v1"
        @JvmStatic fun orientation(file: File): Matrix = Matrix().apply {
            try {
                val exif = ExifInterface(file)
                if (exif.isFlipped) setScale(-1f, 1f)
                postRotate(exif.rotationDegrees.toFloat())
            } catch (_: IOException) {
                // The decoder can still render an image without readable EXIF.
            }
        }
    }
}
