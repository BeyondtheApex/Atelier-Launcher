package dev.flutterlauncher.runner

import android.graphics.SurfaceTexture
import android.os.*
import android.view.*
import android.widget.FrameLayout
import io.flutter.embedding.android.FlutterView
import io.flutter.embedding.engine.FlutterEngine
import io.flutter.embedding.engine.renderer.FlutterUiDisplayListener
import io.flutter.plugin.common.MethodChannel
import dev.flutterlauncher.contract.LayerBridge

/** A launcher window hosts a second texture. Only its Surface crosses Binder, never frame pixels. */
internal class PreviewComposition(private val host: RunnerPreviewWindow, private val view: FlutterView,
                                  private val engine: FlutterEngine) : TextureView.SurfaceTextureListener {
    private val role = requireNotNull(host.intent.getStringExtra("outputTarget"))
    private val paper = role == "wallpaper"
    private val messenger = engine.dartExecutor.binaryMessenger
    private val channel = MethodChannel(messenger, "dev.flutterlauncher/live-wallpaper")
    private val bridge = LayerBridge(host, messenger, requireNotNull(host.intent.getStringExtra("previewId")),
        role, requireNotNull(host.intent.getStringExtra("project"))) { state() }
    private var hosted = false
    private var visible = true
    private var foreground = true
    private var peer: Messenger? = null
    private var remote: Surface? = null
    private var texture: TextureView? = null
    private var closed = false
    private var callback: Messenger? = null
    private var firstFrame = false
    private val display = object : FlutterUiDisplayListener {
        override fun onFlutterUiDisplayed() { firstFrame = true; register() }
        override fun onFlutterUiNoLongerDisplayed() = Unit
    }
    private val endpoint = Messenger(Handler(Looper.getMainLooper()) { msg ->
        if (!closed) when (msg.what) {
            1 -> configure(msg.data)
            2 -> if (paper) surface(msg.data)
            3 -> if (paper && hosted && visible) {
                @Suppress("DEPRECATION")
                msg.data.getParcelable<MotionEvent>("touch")?.let { touch(it); it.recycle() }
            }
            4 -> if (paper && hosted) { foreground = msg.arg1 == 1; refresh() }
        }
        true
    })
    init {
        engine.renderer.addIsDisplayingFlutterUiListener(display)
        if (paper) channel.setMethodCallHandler { call, result ->
            when (call.method) {
                "current" -> result.success(state())
                "color", "palette" -> result.success(null)
                else -> result.notImplemented()
            }
        }
    }
    fun ready(target: Messenger) { if (!closed && callback == null) { callback = target; register() } }
    private var registered = false
    private fun register() {
        val target = callback ?: return
        if (firstFrame && !registered) {
            try {
                target.send(Message.obtain(null, 1).apply { replyTo = endpoint })
                registered = true
            } catch (_: RemoteException) { host.finish() }
        }
    }
    private fun state() = mapOf("visible" to (visible && foreground), "preview" to true,
        "width" to view.width, "height" to view.height, "density" to host.resources.displayMetrics.density)
    private fun send(message: Message) { try { peer?.send(message) } catch (_: RemoteException) { } }
    private fun configure(data: Bundle) {
        val desktop = data.getBoolean("desktop")
        val background = data.getBoolean("paper")
        visible = if (paper) background else desktop
        if (paper) {
            val was = hosted
            hosted = data.getBoolean("hosted")
            if (hosted && !was) view.detachFromFlutterEngine()
            if (!hosted && was) {
                surface(Bundle())
                view.attachToFlutterEngine(engine)
                foreground = host.hasWindowFocus()
            }
        } else {
            view.alpha = if (desktop) 1f else 0f
            view.importantForAccessibility = if (desktop) View.IMPORTANT_FOR_ACCESSIBILITY_AUTO else View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
            if (!desktop) {
                view.clearFocus()
                host.getSystemService(android.view.inputmethod.InputMethodManager::class.java).hideSoftInputFromWindow(view.windowToken, 0)
            }
            val previous = peer
            peer = data.getBinder("peer")?.let { Messenger(it) }
            val parent = host.findViewById<FrameLayout>(android.R.id.content)
            if (peer != null && texture == null) {
                texture = TextureView(host).also { t ->
                    t.isOpaque = false
                    t.surfaceTextureListener = this
                    parent.addView(t, 0, FrameLayout.LayoutParams(-1,-1))
                    t.setOnTouchListener { _, event ->
                        if (visible) false else {
                            send(Message.obtain(null, 3).apply { this.data = Bundle().apply { putParcelable("touch", event) } })
                            true
                        }
                    }
                }
            } else if (peer == null) {
                texture?.let { parent.removeView(it) }
                texture = null
            }
            texture?.let { t ->
                t.alpha = if (background) 1f else 0f
                t.isClickable = !desktop
                view.visibility = if (desktop) View.VISIBLE else View.INVISIBLE
                if (previous != peer) t.surfaceTexture?.let { onSurfaceTextureAvailable(it,t.width,t.height) }
            }
            if (peer == null) view.visibility = View.VISIBLE
        }
        refresh()
    }
    fun touch(event: MotionEvent) {
        if (paper) channel.invokeMethod("touch", mapOf("action" to event.actionMasked, "x" to event.x, "y" to event.y,
            "pointerId" to event.getPointerId(event.actionIndex), "uptimeMs" to event.eventTime,
            "receivedNs" to SystemClock.elapsedRealtimeNanos()))
    }
    fun active(value: Boolean) {
        if (!hosted) { foreground = value; refresh() }
        else if (!value) refresh()
    }
    private fun refresh() {
        host.surfaceActive(visible && foreground && (!hosted || remote?.isValid == true))
        if (!paper) send(Message.obtain(null, 4, if (foreground) 1 else 0, 0))
        if (visible && foreground) {
            engine.lifecycleChannel.aWindowIsFocused()
            engine.lifecycleChannel.appIsResumed()
        } else engine.lifecycleChannel.appIsPaused()
        if (paper) channel.invokeMethod("state", state())
    }
    @Suppress("DEPRECATION")
    private fun surface(b: Bundle) {
        val surface = b.getParcelable<Surface>("surface")
        if (remote != null) engine.renderer.stopRenderingToSurface()
        remote?.release()
        remote = surface
        if (surface == null) host.surfaceActive(false)
        if (surface != null && surface.isValid) {
            engine.renderer.startRenderingToSurface(surface, false)
            val w = b.getInt("width")
            val h = b.getInt("height")
            engine.renderer.surfaceChanged(w, h)
            engine.renderer.setViewportMetrics(view.viewportMetrics.apply {
                width = w
                height = h
                minWidth = w
                maxWidth = w
                minHeight = h
                maxHeight = h
            })
            refresh()
        }
    }
    override fun onSurfaceTextureAvailable(t: SurfaceTexture, w: Int, h: Int) {
        if (w <= 0 || h <= 0) return
        val surface = Surface(t)
        try {
            send(Message.obtain(null,2).apply { data = Bundle().apply {
                putParcelable("surface",surface)
                putInt("width",w)
                putInt("height",h)
            } })
        } finally { surface.release() }
    }
    override fun onSurfaceTextureSizeChanged(t: SurfaceTexture,w: Int,h: Int) = onSurfaceTextureAvailable(t,w,h)
    override fun onSurfaceTextureUpdated(t: SurfaceTexture) = Unit
    override fun onSurfaceTextureDestroyed(t: SurfaceTexture): Boolean {
        send(Message.obtain(null,2))
        return true
    }
    fun close() {
        closed = true
        host.surfaceActive(false)
        engine.renderer.removeIsDisplayingFlutterUiListener(display)
        texture?.surfaceTextureListener = null
        if (remote != null) surface(Bundle())
        bridge.close()
    }
}
