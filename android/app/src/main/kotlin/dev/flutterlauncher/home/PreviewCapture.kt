package dev.flutterlauncher.home

import android.annotation.SuppressLint
import android.app.WallpaperManager
import dev.flutterlauncher.contract.trimPreviewCaptures
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Shader
import android.os.Handler
import android.os.Looper
import android.util.DisplayMetrics
import android.view.View
import io.flutter.embedding.android.FlutterFragment
import io.flutter.embedding.engine.FlutterEngine
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.roundToInt

/** Manual attachment from the active Flutter surface. Only the renderer read runs on the UI thread. */
internal object PreviewCapture {
    private data class Frame(val bitmap: Bitmap, val crop: Rect, val surface: Rect, val display: Rect)

    @JvmStatic fun directory(context: Context, project: String): File {
        val id = if (project == ProfileStore.BUILTIN) project else UUID.fromString(project).toString()
        return File(context.cacheDir, "preview-captures/$id")
    }

    @JvmStatic @Throws(IOException::class)
    fun save(context: Context, project: String, engine: FlutterEngine, maxEdge: Int, session: String? = null): Map<String, Any> {
        if (maxEdge !in 128..1600) throw HostError("invalid_argument", "预览图长边可设为 128 至 1600 像素")
        val pending = CompletableFuture<Frame>()
        Handler(Looper.getMainLooper()).post {
            if (!pending.isCancelled) {
                try {
                    val frame = frame(context as HomeActivity, engine)
                    if (!pending.complete(frame)) frame.bitmap.recycle()
                } catch (failure: RuntimeException) {
                    pending.completeExceptionally(failure)
                }
            }
        }
        val frame = try {
            pending.get(8, TimeUnit.SECONDS)
        } catch (timeout: TimeoutException) {
            if (!pending.cancel(false)) pending.thenAccept { it.bitmap.recycle() }
            throw HostError("capture_timeout", "预览引擎未及时返回画面")
        } catch (interrupted: InterruptedException) {
            if (!pending.cancel(false)) pending.thenAccept { it.bitmap.recycle() }
            Thread.currentThread().interrupt()
            throw IOException("截图已中断", interrupted)
        } catch (failure: ExecutionException) {
            throw (failure.cause as? HostError ?: HostError("surface_unavailable", "预览引擎已分离"))
        }
        val original = frame.bitmap
        try {
            val crop = frame.crop
            val scale = minOf(1.0, maxEdge.toDouble() / maxOf(crop.width(), crop.height()))
            val bitmap = Bitmap.createBitmap(maxOf(1, (crop.width() * scale).roundToInt()),
                maxOf(1, (crop.height() * scale).roundToInt()), Bitmap.Config.ARGB_8888)
            try {
                val canvas = Canvas(bitmap)
                canvas.scale(bitmap.width.toFloat() / crop.width(), bitmap.height.toFloat() / crop.height())
                canvas.translate(-crop.left.toFloat(), -crop.top.toFloat())
                val layers = session?.let { CaptureLayers.attachment(context, project, it, "auto", true, scale) }
                val background = layers?.second ?: wallpaper(context, frame, canvas)
                try {
                    canvas.drawBitmap(layers?.first ?: original, null, Rect(0, 0, original.width, original.height),
                        Paint(Paint.FILTER_BITMAP_FLAG))
                } finally { layers?.first?.recycle() }
                val directory = Files.createDirectories(directory(context, project).toPath())
                val file = directory.resolve("${UUID.randomUUID()}.png")
                val temp = Files.createTempFile(directory, ".capture-", ".tmp")
                try {
                    Files.newOutputStream(temp).use {
                        if (!bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) throw IOException("无法编码 PNG")
                    }
                    Files.move(temp, file, StandardCopyOption.ATOMIC_MOVE)
                } finally {
                    Files.deleteIfExists(temp)
                }
                trimPreviewCaptures(directory, file)
                return mapOf("capture" to file.fileName.toString(), "file" to file.toString(),
                    "width" to bitmap.width, "height" to bitmap.height, "surfaceWidth" to original.width,
                    "surfaceHeight" to original.height, "surface" to "flutter",
                    "crop" to listOf(crop.left, crop.top, crop.right, crop.bottom), "background" to background)
            } finally {
                bitmap.recycle()
            }
        } finally {
            original.recycle()
        }
    }

    private fun frame(activity: HomeActivity, engine: FlutterEngine): Frame {
        val view = activity.findViewById<View>(FlutterFragment.FLUTTER_VIEW_ID)
        if (view == null || view.width == 0 || view.height == 0)
            throw HostError("surface_unavailable", "Flutter 表面尚未就绪")
        val origin = IntArray(2).also(view::getLocationOnScreen)
        val surface = Rect(origin[0], origin[1], origin[0] + view.width, origin[1] + view.height)
        val visible = Rect(surface)
        if (AgentOverlay.keyboardVisible(activity)) {
            val window = Rect().also(AgentOverlay.keyboardWindow(activity)::getWindowVisibleDisplayFrame)
            if (!visible.intersect(window)) throw HostError("surface_unavailable", "键盘遮挡整个表面")
        }
        val bitmap = engine.renderer.bitmap ?: throw HostError("surface_unavailable", "当前没有可读取的 Flutter 帧")
        visible.offset(-surface.left, -surface.top)
        val sx = bitmap.width.toFloat() / surface.width()
        val sy = bitmap.height.toFloat() / surface.height()
        val crop = Rect(floor(visible.left * sx).toInt(), floor(visible.top * sy).toInt(),
            minOf(bitmap.width, ceil(visible.right * sx).toInt()), minOf(bitmap.height, ceil(visible.bottom * sy).toInt()))
        val metrics = DisplayMetrics().also(activity.windowManager.defaultDisplay::getRealMetrics)
        return Frame(bitmap, crop, surface, Rect(0, 0, metrics.widthPixels, metrics.heightPixels))
    }

    @SuppressLint("MissingPermission")
    private fun wallpaper(context: Context, frame: Frame, canvas: Canvas): String {
        val paint = Paint(Paint.FILTER_BITMAP_FLAG)
        canvas.save()
        try {
            canvas.scale(frame.bitmap.width.toFloat() / frame.surface.width(), frame.bitmap.height.toFloat() / frame.surface.height())
            canvas.translate(-frame.surface.left.toFloat(), -frame.surface.top.toFloat())
            val manager = context.getSystemService(WallpaperManager::class.java)
            if (manager != null && manager.wallpaperInfo == null) {
                manager.getWallpaperFile(WallpaperManager.FLAG_SYSTEM)?.use { fd ->
                    val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                    BitmapFactory.decodeFileDescriptor(fd.fileDescriptor, null, options)
                    options.inJustDecodeBounds = false
                    options.inSampleSize = 1
                    while (maxOf(options.outWidth, options.outHeight) / options.inSampleSize > 4096) options.inSampleSize *= 2
                    val paper = BitmapFactory.decodeFileDescriptor(fd.fileDescriptor, null, options)
                    if (paper != null) {
                        try {
                            val ratio = maxOf(frame.display.width().toFloat() / paper.width, frame.display.height().toFloat() / paper.height)
                            val w = paper.width * ratio
                            val h = paper.height * ratio
                            val x = (frame.display.width() - w) / 2
                            val y = (frame.display.height() - h) / 2
                            canvas.drawBitmap(paper, null, RectF(x, y, x + w, y + h), paint)
                        } finally {
                            paper.recycle()
                        }
                        return "system"
                    }
                }
            }
        } catch (_: IOException) {
            // The wallpaper provider may disappear before the image is decoded.
        } catch (_: RuntimeException) {
            // The system may restrict access to the current wallpaper.
        } finally {
            canvas.restore()
        }
        val width = frame.bitmap.width.toFloat()
        val height = frame.bitmap.height.toFloat()
        paint.shader = LinearGradient(0f, 0f, width, height, 0xff738792.toInt(), 0xff4e6464.toInt(), Shader.TileMode.CLAMP)
        canvas.drawRect(0f, 0f, width, height, paint)
        return "sample"
    }
}
