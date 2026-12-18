package dev.flutterlauncher.runner

import android.graphics.SurfaceTexture
import android.graphics.BitmapFactory
import android.graphics.drawable.GradientDrawable
import android.widget.ImageView
import dev.flutterlauncher.contract.PreviewBackground
import android.os.*
import android.view.*
import android.widget.FrameLayout
import io.flutter.embedding.android.FlutterView
import io.flutter.embedding.engine.FlutterEngine
import io.flutter.embedding.engine.renderer.FlutterUiDisplayListener
import io.flutter.plugin.common.MethodChannel
import dev.flutterlauncher.contract.LayerBridge
import dev.flutterlauncher.contract.HiddenLayer
import dev.flutterlauncher.contract.WallpaperSurface
import io.flutter.embedding.engine.renderer.FlutterRenderer

/** A launcher window hosts a second texture. Only its Surface crosses Binder, never frame pixels. */
internal class PreviewComposition(private val host: RunnerPreviewWindow, private val view: FlutterView,
                                  private val engine: FlutterEngine, private val local: TextureView) : TextureView.SurfaceTextureListener {
    private val role = requireNotNull(host.intent.getStringExtra("outputTarget"))
    private val paper = role == "wallpaper"
    private val messenger = engine.dartExecutor.binaryMessenger
    private val channel = MethodChannel(messenger, "dev.flutterlauncher/live-wallpaper")
    private var hosted = false
    private var shown = true
    private var running = true
    private var windowActive = false
    private var hostActive = false
    private var remoteWidth = 0
    private var remoteHeight = 0
    private var remoteDensity = host.resources.displayMetrics.density
    private var launcher: Messenger? = null
    private var peer: Messenger? = null
    private var remote: Surface? = null
    private var texture: TextureView? = null
    private var closed = false
    private var backdrop: ImageView? = null
    private var customBackground = false
    private val bridge = LayerBridge(host, messenger, requireNotNull(host.intent.getStringExtra("previewId")),
        role, requireNotNull(host.intent.getStringExtra("project"))) { state() }
    private val localListener = requireNotNull(local.surfaceTextureListener)
    private var callback: Messenger? = null
    private var firstFrame = false
    private val display = object : FlutterUiDisplayListener {
        override fun onFlutterUiDisplayed() { firstFrame = true; register() }
        override fun onFlutterUiNoLongerDisplayed() = Unit
    }
    private val endpoint: Messenger = Messenger(Handler(Looper.getMainLooper()) { msg ->
        if (!closed) when (msg.what) {
            1 -> configure(msg.data)
            2 -> if (paper) {
                if (hosted && msg.replyTo == launcher) surface(msg.data)
                else {
                    @Suppress("DEPRECATION")
                    msg.data.getParcelable<Surface>("surface")?.release()
                }
            }
            3 -> if (paper && hosted && msg.replyTo == launcher && shown) {
                @Suppress("DEPRECATION")
                msg.data.getParcelable<MotionEvent>("touch")?.let { touch(it); it.recycle() }
            }
            4 -> if (paper && hosted && msg.replyTo == launcher) { hostActive = msg.arg1 == 1; refresh() }
            5 -> if (!paper && msg.replyTo == peer) publishSurface()
        }
        true
    })
    init {
        local.surfaceTextureListener = object : TextureView.SurfaceTextureListener by localListener {
            override fun onSurfaceTextureAvailable(t: SurfaceTexture, w: Int, h: Int) {
                localListener.onSurfaceTextureAvailable(t, w, h)
                if (!hosted) refresh()
            }
            override fun onSurfaceTextureSizeChanged(t: SurfaceTexture, w: Int, h: Int) {
                localListener.onSurfaceTextureSizeChanged(t, w, h)
                if (!hosted) refresh()
            }
            override fun onSurfaceTextureDestroyed(t: SurfaceTexture): Boolean {
                if (!hosted) refresh(detaching = true)
                return localListener.onSurfaceTextureDestroyed(t)
            }
        }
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
    private fun output(detaching: Boolean = false): WallpaperSurface {
        val attached = !detaching && if (hosted) remote?.isValid == true else local.isAvailable
        return WallpaperSurface(attached, running && (if (hosted) hostActive else windowActive),
            if (hosted) remoteWidth else local.width, if (hosted) remoteHeight else local.height,
            if (hosted) remoteDensity else host.resources.displayMetrics.density,
            view.display?.displayId ?: host.windowManager.defaultDisplay.displayId)
    }

    private fun state() = output().state().let {
        if (paper) it else it + (PreviewBackground.KEY to customBackground)
    }
    private fun send(message: Message) {
        message.replyTo = endpoint
        try { peer?.send(message) } catch (_: RemoteException) { }
    }

    private fun publishSurface() {
        texture?.let { t -> t.surfaceTexture?.let { onSurfaceTextureAvailable(it, t.width, t.height) } }
    }

    private fun configure(data: Bundle) {
        val desktop = data.getBoolean("desktop")
        val background = data.getBoolean("paper")
        shown = if (paper) background else desktop
        val behavior = HiddenLayer.entries.firstOrNull { it.name == data.getString("whenHidden") }
            ?: HiddenLayer.KEEP_RUNNING
        running = behavior.running(shown)
        bridge.setEnabled(behavior.linked(shown))
        if (paper) {
            val next = data.getBinder("launcher")?.let { Messenger(it) }
            if (launcher != next) {
                val wasHosted = hosted
                launcher = next
                hosted = next != null
                hostActive = false
                releaseSurface()
                if (!wasHosted && hosted) view.detachFromFlutterEngine()
                if (wasHosted && !hosted) view.attachToFlutterEngine(engine)
                // Either endpoint may receive its configuration first.
                try { next?.send(Message.obtain(null, 5).apply { replyTo = endpoint }) }
                catch (_: RemoteException) { }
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
            setBackground(parent, data)
            if (peer != null && texture == null) {
                texture = TextureView(host).also { t ->
                    t.isOpaque = false
                    t.surfaceTextureListener = this
                    parent.addView(t, 0, FrameLayout.LayoutParams(-1,-1))
                    t.setOnTouchListener { _, _ -> !shown }
                }
            } else if (peer == null) {
                texture?.let { it.surfaceTextureListener = null; parent.removeView(it) }
                texture = null
            }
            texture?.let { t ->
                t.alpha = if (background) 1f else 0f
                t.isClickable = !desktop
                if (previous != peer) publishSurface()
            }
        }
        refresh()
    }
    @Suppress("DEPRECATION")
    private fun setBackground(parent: FrameLayout, data: Bundle) {
        val choice = PreviewBackground.read(data.getString(PreviewBackground.KEY)).active(peer != null)
        val photo = data.getParcelable<ParcelFileDescriptor>(PreviewBackground.IMAGE)
        backdrop?.let { parent.removeView(it) }
        backdrop = null
        val system = peer == null && (choice == PreviewBackground.SYSTEM || choice == PreviewBackground.DEFAULT)
        val flag = WindowManager.LayoutParams.FLAG_SHOW_WALLPAPER
        if (system) host.window.addFlags(flag) else host.window.clearFlags(flag)
        customBackground = choice != PreviewBackground.DEFAULT
        channel.invokeMethod(PreviewBackground.KEY, customBackground)
        if (choice != PreviewBackground.PHOTO && choice != PreviewBackground.GRADIENT) {
            photo?.close()
            return
        }
        val image = ImageView(host).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        backdrop = image
        parent.addView(image, 0, FrameLayout.LayoutParams(-1, -1))
        if (choice == PreviewBackground.GRADIENT) {
            image.setImageDrawable(GradientDrawable(GradientDrawable.Orientation.TL_BR,
                intArrayOf(0xff354c44.toInt(), 0xff243a34.toInt(), 0xff132724.toInt())))
        } else if (photo != null) {
            AsyncTask.THREAD_POOL_EXECUTOR.execute {
                val bitmap = runCatching { photo.use { BitmapFactory.decodeFileDescriptor(it.fileDescriptor) } }.getOrNull()
                host.runOnUiThread {
                    if (closed || backdrop !== image) bitmap?.recycle()
                    else image.setImageBitmap(bitmap)
                }
            }
        }
    }

    val acceptsInput get() = shown && !hosted

    fun touch(event: MotionEvent) {
        if (!paper) {
            if (windowActive && peer != null && texture?.alpha == 1f) send(Message.obtain(null, 3).apply {
                data = Bundle().apply { putParcelable("touch", event) }
            })
            return
        }
        if (shown && output().visible) channel.invokeMethod("touch", mapOf("action" to event.actionMasked,
            "x" to event.x, "y" to event.y, "pointerId" to event.getPointerId(event.actionIndex),
            "uptimeMs" to event.eventTime, "receivedNs" to SystemClock.elapsedRealtimeNanos()))
    }

    fun active(value: Boolean) {
        windowActive = value
        if (!hosted) refresh()
    }

    fun focus(focused: Boolean) {
        if (!paper && running) {
            if (focused) engine.lifecycleChannel.aWindowIsFocused() else engine.lifecycleChannel.noWindowsAreFocused()
        }
    }

    private fun refresh(detaching: Boolean = false) {
        if (closed) return
        val output = output(detaching)
        host.surfaceActive(output.visible)
        // The hosting window can still be foreground when its launcher layer is paused.
        if (!paper) send(Message.obtain(null, 4, if (windowActive && output.attached) 1 else 0, 0))
        if (output.visible) {
            if (paper || host.hasWindowFocus()) engine.lifecycleChannel.aWindowIsFocused()
            engine.lifecycleChannel.appIsResumed()
        } else engine.lifecycleChannel.appIsPaused()
        if (paper) channel.invokeMethod("state", output.state())
    }

    private fun releaseSurface() {
        if (remote != null) engine.renderer.stopRenderingToSurface()
        remote?.release()
        remote = null
        remoteWidth = 0
        remoteHeight = 0
    }

    @Suppress("DEPRECATION")
    private fun surface(b: Bundle) {
        releaseSurface()
        val surface = b.getParcelable<Surface>("surface")
        val w = b.getInt("width")
        val h = b.getInt("height")
        if (surface != null && surface.isValid && w > 0 && h > 0) {
            remote = surface
            remoteWidth = w
            remoteHeight = h
            remoteDensity = b.getFloat("density", host.resources.displayMetrics.density)
            hostActive = b.getBoolean("active")
            engine.renderer.startRenderingToSurface(surface, false)
            engine.updateDisplayMetrics(w.toFloat(), h.toFloat(), remoteDensity)
            engine.renderer.surfaceChanged(w, h)
            engine.renderer.setViewportMetrics(FlutterRenderer.ViewportMetrics().apply {
                width = w
                height = h
                minWidth = w
                maxWidth = w
                minHeight = h
                maxHeight = h
                devicePixelRatio = remoteDensity
                physicalTouchSlop = ViewConfiguration.get(host).scaledTouchSlop
            })
        } else surface?.release()
        refresh()
    }
    override fun onSurfaceTextureAvailable(t: SurfaceTexture, w: Int, h: Int) {
        if (w <= 0 || h <= 0) return
        val surface = Surface(t)
        try {
            send(Message.obtain(null,2).apply { data = Bundle().apply {
                putParcelable("surface",surface)
                putInt("width",w)
                putInt("height",h)
                putFloat("density",host.resources.displayMetrics.density)
                putBoolean("active",windowActive && local.isAvailable)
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
        backdrop?.let { (it.parent as? ViewGroup)?.removeView(it) }
        backdrop = null
        host.surfaceActive(false)
        engine.renderer.removeIsDisplayingFlutterUiListener(display)
        texture?.surfaceTextureListener = null
        local.surfaceTextureListener = localListener
        if (!paper) send(Message.obtain(null, 2))
        releaseSurface()
        bridge.close()
    }
}
