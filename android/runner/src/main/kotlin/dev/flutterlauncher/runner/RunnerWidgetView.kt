package dev.flutterlauncher.runner

import android.content.Context
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.media.ImageReader
import android.os.Handler
import android.os.Looper
import android.view.MotionEvent
import android.view.View
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.TextView
import dev.flutterlauncher.contract.IPreviewQueries
import dev.flutterlauncher.contract.IRunner
import io.flutter.plugin.common.StandardMessageCodec
import io.flutter.plugin.platform.PlatformView
import io.flutter.plugin.platform.PlatformViewFactory
import org.json.JSONArray

/** Displays frames produced by the host's widget display. No timer or frame polling is needed. */
internal class RunnerWidgetView(private val peer: IPreviewQueries) : PlatformViewFactory(StandardMessageCodec.INSTANCE) {
    override fun create(context: Context, viewId: Int, args: Any?): PlatformView =
        WidgetFrame(context, args as? String ?: throw IllegalArgumentException("Invalid widget handle"))

    private inner class WidgetFrame(context: Context, private val handle: String) : FrameLayout(context), PlatformView, dev.flutterlauncher.contract.WidgetFrameSource {
        override var onWidgetFrame: (() -> Unit)? = null
        private val image = ImageView(context).apply { scaleType = ImageView.ScaleType.MATRIX }
        private val error = TextView(context)
        private var reader: ImageReader? = null
        private var mount: String? = null
        private var bitmap: Bitmap? = null
        private var disposed = false
        init {
            addView(image)
            addView(error)
            isClickable = true
        }
        override fun getView(): View = this
        override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
            super.onSizeChanged(w, h, oldw, oldh)
            release()
            if (disposed || w <= 0 || h <= 0) return
            try {
                require(w <= 4096 && h <= 4096 && w.toLong() * h <= 4096L * 2048)
                val target = ImageReader.newInstance(w, h, PixelFormat.RGBA_8888, 2)
                reader = target
                target.setOnImageAvailableListener({ available ->
                    if (reader === available) available.acquireLatestImage()?.use { frame ->
                        val plane = frame.planes.single()
                        val stride = plane.rowStride / plane.pixelStride
                        val pixels = bitmap?.takeIf { it.width == stride && it.height == h }
                            ?: Bitmap.createBitmap(stride, h, Bitmap.Config.ARGB_8888).also { bitmap = it }
                        val buffer = plane.buffer
                        // Some image producers omit final-row padding from the mapped buffer.
                        if (buffer.remaining() >= pixels.byteCount) pixels.copyPixelsFromBuffer(buffer)
                        else {
                            val padded = java.nio.ByteBuffer.allocateDirect(pixels.byteCount)
                            padded.put(buffer)
                            padded.rewind()
                            pixels.copyPixelsFromBuffer(padded)
                        }
                        image.setImageBitmap(pixels)
                        image.invalidate()
                        onWidgetFrame?.invoke()
                    }
                }, Handler(Looper.getMainLooper()))
                val result = peer.mountWidget(IRunner.PROTOCOL_VERSION, handle, w, h, target.surface)
                check(result.getString("error") == null) { result.getString("message") ?: "Widget unavailable" }
                mount = JSONArray(result.getString("value")).getString(0)
                error.text = null
            } catch (failure: Exception) {
                release()
                error.text = failure.message
            }
        }
        override fun onTouchEvent(event: MotionEvent): Boolean {
            val id = mount ?: return false
            if (event.actionMasked == MotionEvent.ACTION_UP) performClick()
            runCatching { peer.widgetTouch(IRunner.PROTOCOL_VERSION, id, event.actionMasked, event.x, event.y) }
            return true
        }
        override fun performClick(): Boolean { super.performClick(); return true }
        private fun release() {
            mount?.let { runCatching { peer.releaseWidgetSurface(IRunner.PROTOCOL_VERSION, it) } }
            mount = null
            reader?.close()
            reader = null
            image.setImageDrawable(null)
            bitmap = null
        }
        override fun dispose() { disposed = true; release() }
    }
}
