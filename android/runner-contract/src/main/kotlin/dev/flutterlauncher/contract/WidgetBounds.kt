package dev.flutterlauncher.contract

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Picture
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.view.View
import io.flutter.plugin.common.BinaryMessenger
import io.flutter.plugin.common.MethodChannel
import io.flutter.plugin.platform.PlatformViewWrapper
import java.util.concurrent.Executors
import kotlin.math.max
import kotlin.math.roundToInt

/** A retained view may be hidden while its activity is still resumed. */
interface WidgetActivity {
    fun setWidgetActive(active: Boolean)
}

interface WidgetFrameSource {
    var onWidgetFrame: (() -> Unit)?
}

/** Observe only the opted-in platform view. Flutter owns the consuming end of
 * its texture, so mirror the same view into a transparent, bounded target.
 * The runner's ImageView already contains the host's rendered frame. */
internal class WidgetBounds(private val view: View, messenger: BinaryMessenger, id: Int) {
    private val channel = MethodChannel(messenger, "dev.flutterlauncher/widget.bounds/$id")
    private val source = view as? WidgetFrameSource
    private var revision = 0
    private var watching = false
    private var active = true
    private var drawing = false
    private var scheduled = false
    private var busy = false
    private var dirty = false
    private var last: List<Double>? = null
    private var sent = false
    private val sample = Runnable { capture() }
    private val resize = View.OnLayoutChangeListener { _, l, t, r, b, ol, ot, or, ob ->
        if (r-l != or-ol || b-t != ob-ot) schedule()
    }

    init {
        channel.setMethodCallHandler { call, result ->
            if (call.method == "active") {
                active = call.arguments == true
                // The texture producer is the wrapper. Hiding its child alone
                // still queues a transparent buffer on every offset change.
                // INVISIBLE preserves layout, the texture and the binding.
                val visibility = if (active) View.VISIBLE else View.INVISIBLE
                view.visibility = visibility
                (view.parent as? PlatformViewWrapper)?.visibility = visibility
                (view as? WidgetActivity)?.setWidgetActive(active)
                if (active) {
                    schedule()
                } else {
                    main.removeCallbacks(sample)
                    scheduled = false
                    dirty = false
                }
                result.success(null)
            } else if (call.method != "watch") {
                result.notImplemented()
            } else {
                stop()
                val token = call.arguments as? Int
                if (token != null) {
                    revision = token
                    watching = true
                    sent = false
                    last = null
                    source?.onWidgetFrame = ::schedule
                    view.addOnLayoutChangeListener(resize)
                    schedule()
                }
                result.success(null)
            }
        }
    }

    private fun schedule() {
        if (!active || !watching || drawing || scheduled) return
        if (busy) { dirty = true; return }
        scheduled = true
        main.postDelayed(sample, if (sent) 110L else 40L)
    }

    private fun capture() {
        scheduled = false
        if (!active || !watching) return
        val width = view.width
        val height = view.height
        if (width <= 0 || height <= 0 || !view.isAttachedToWindow) return
        val scale = minOf(1f, 384f / max(width, height))
        val w = max(1, (width * scale).roundToInt())
        val h = max(1, (height * scale).roundToInt())
        val token = revision
        drawing = true
        val picture = Picture()
        val recording = runCatching {
            val canvas = picture.beginRecording(w, h)
            canvas.scale(w.toFloat() / width, h.toFloat() / height)
            view.draw(canvas)
            picture.endRecording()
        }
        drawing = false
        busy = true
        worker.execute {
            val result = runCatching {
                recording.getOrThrow()
                val bitmap = if (Build.VERSION.SDK_INT >= 28) {
                    Bitmap.createBitmap(picture, w, h, Bitmap.Config.ARGB_8888)
                } else {
                    Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888).also { Canvas(it).drawPicture(picture) }
                }
                val pixels = IntArray(w * h)
                bitmap.getPixels(pixels, 0, w, 0, 0, w, h)
                bitmap.recycle()
                WidgetEdges.detect(pixels, w, h)
            }.getOrNull()
            main.post {
                busy = false
                if (active && watching && revision == token && width == view.width && height == view.height) {
                    if (!sent || result != last) {
                        channel.invokeMethod("bounds", listOf(token, result))
                        sent = true
                        last = result
                    }
                }
                if (dirty) { dirty = false; schedule() }
            }
        }
    }

    private fun stop() {
        watching = false
        source?.onWidgetFrame = null
        view.removeOnLayoutChangeListener(resize)
        main.removeCallbacks(sample)
        dirty = false
        scheduled = false
    }

    fun dispose() {
        stop()
        channel.setMethodCallHandler(null)
    }

    companion object {
        private val main = Handler(Looper.getMainLooper())
        private val worker = Executors.newSingleThreadExecutor { Thread(it, "widget-bounds") }
    }
}
