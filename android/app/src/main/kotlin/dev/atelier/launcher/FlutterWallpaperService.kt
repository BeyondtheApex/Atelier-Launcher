package dev.atelier.launcher

import android.app.WallpaperColors
import android.content.*
import android.graphics.Color
import android.hardware.display.DisplayManager
import android.os.*
import android.service.wallpaper.WallpaperService
import android.view.MotionEvent
import android.view.SurfaceHolder
import io.flutter.FlutterInjector
import io.flutter.embedding.engine.FlutterEngine
import io.flutter.embedding.engine.FlutterJNI
import io.flutter.embedding.engine.dart.DartExecutor
import io.flutter.embedding.engine.renderer.FlutterRenderer
import io.flutter.embedding.engine.renderer.FlutterUiDisplayListener
import io.flutter.plugin.common.MethodChannel
import java.util.concurrent.Executors

// Keep the bundled AOT snapshot and independently deployed snapshots in
// separate processes. Android may preview both while the other is active.
class FolioWallpaperService : FlutterWallpaperService()

open class FlutterWallpaperService : WallpaperService() {
    private val main = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadExecutor()
    private val engines = mutableSetOf<Layer>()
    private var version: DesktopDeployment.Version? = null
    private lateinit var screenEvents: ScreenEvents
    private var confirmed = false
    private var loaded = false
    private var alive = true

    private val switch = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action == SystemPalette.REFRESH) engines.forEach { it.syncPrimary() }
            else if (intent.action == WallpaperDeployment.CHANGED) restart()
        }
    }

    // Flutter loads one AOT snapshot per process. Only retire this wallpaper process.
    private fun restart() {
        android.os.Process.killProcess(android.os.Process.myPid())
    }

    override fun onCreate() {
        super.onCreate()
        screenEvents = ScreenEvents(this) { event ->
            engines.forEach { layer ->
                if (!layer.isPreview) layer.channel?.invokeMethod("screen", event)
            }
        }
        val filter = IntentFilter(SystemPalette.REFRESH)
        if (this !is FolioWallpaperService) filter.addAction(WallpaperDeployment.CHANGED)
        androidx.core.content.ContextCompat.registerReceiver(this, switch, filter,
            androidx.core.content.ContextCompat.RECEIVER_NOT_EXPORTED)
        if (this is FolioWallpaperService) {
            loaded = true
            return
        }
        worker.execute {
            val selected = runCatching { WallpaperDeployment.choose(this) }.getOrNull()
            main.post {
                if (!alive || version != null) return@post
                loaded = true
                version = selected
                engines.toList().forEach { it.attach() }
            }
        }
    }

    override fun onDestroy() {
        alive = false
        screenEvents.close()
        unregisterReceiver(switch)
        worker.shutdown()
        super.onDestroy()
    }

    override fun onCreateEngine(): Engine = Layer()

    private inner class Layer : Engine(), DisplayManager.DisplayListener {
        private val displays = getSystemService(DisplayManager::class.java)!!
        private val screenId get() = if (Build.VERSION.SDK_INT >= 30) displayContext?.display?.displayId ?: 0 else 0
        private var lastRotation = -1

        override fun onDisplayAdded(displayId: Int) = Unit
        override fun onDisplayRemoved(displayId: Int) = Unit
        override fun onDisplayChanged(displayId: Int) {
            // Opposite landscape orientations can share the same surface size.
            if (!attached || displayId != screenId) return
            val rotation = displays.getDisplay(displayId)?.rotation ?: return
            if (rotation != lastRotation) channel?.invokeMethod("state", state())
        }

        var runtime: FlutterEngine? = null
        var channel: MethodChannel? = null
        var bridge: dev.flutterlauncher.contract.LayerBridge? = null
        private var automation: AutomationBinding? = null
        private var offsetX = 0
        private var offsetY = 0
        var sensors: MotionSensors? = null
        var attached = false
        var width = 0
        var height = 0
        private var palette = listOf(0xff17232c.toInt())
        private var reportedPrimary: Int? = null
        private var reportedStyle: String? = null
        private var appliedWithGrant = false
        private val submitPrimary = Runnable {
            val primary = reportedPrimary ?: return@Runnable
            val style = reportedStyle
            if (alive && this in engines && !isPreview && !worker.isShutdown) {
                worker.execute {
                    val theme = ProfileTheme.current(this@FlutterWallpaperService)
                    SystemPalette.apply(this@FlutterWallpaperService, theme.seed ?: primary, if (theme.seed != null) theme.style else style)
                }
            }
        }

        fun syncPrimary() {
            if (isPreview || reportedPrimary == null || !alive) return
            appliedWithGrant = SystemPalette.granted(this@FlutterWallpaperService)
            if (Build.VERSION.SDK_INT >= 31 && appliedWithGrant && !main.hasCallbacks(submitPrimary)) main.postDelayed(submitPrimary, 350)
        }

        val watchdog = Runnable { if (!confirmed && attached && isVisible) restart() }
        override fun onCreate(holder: SurfaceHolder) {
            super.onCreate(holder)
            engines.add(this)
            displays.registerDisplayListener(this, main)
            setTouchEventsEnabled(true)
            setOffsetNotificationsEnabled(true)
        }

        override fun onSurfaceChanged(holder: SurfaceHolder, format: Int, w: Int, h: Int) {
            super.onSurfaceChanged(holder, format, w, h)
            width = w
            height = h
            attach()
        }

        fun attach() {
            if (width <= 0 || height <= 0 || !surfaceHolder.surface.isValid || this !in engines) return
            if (!loaded) return
            val v = version ?: DesktopDeployment.Version.builtin()
            android.util.Log.i("FlutterPaper", "surface ${width}x$height preview=$isPreview loaded=$loaded visible=$isVisible")
            val c = this@FlutterWallpaperService
            // Only reviewed deployments use a separate snapshot and asset archive.
            val path = if (v.project() == ProfileStore.BUILTIN) null
                else FormalBuilds.directory(c, v.project(), v.build())
            val fresh = runtime == null
            val engine = runtime ?: run {
                if (path != null && !installed) {
                    val assets = ProjectAssets.open(c, path.resolve(ProjectAssets.FILENAME))
                    FlutterInjector.setInstance(FlutterInjector.Builder().setFlutterJNIFactory(object : FlutterJNI.Factory() {
                        override fun provideFlutterJNI() = ProjectFlutterJNI(assets)
                    }).build())
                    installed = true
                }
                FlutterEngine(c, path?.let { arrayOf("--aot-shared-library-name=" + it.resolve("libapp.so")) } ?: emptyArray(), false).also { runtime = it }
            }
            if (fresh) {
                val messenger = engine.dartExecutor.binaryMessenger
                val caps = if (path == null) ShellCapabilities.builtin(c) else ShellCapabilities.load(path.resolve("declarations.json"))
                val inputs = MotionSensors(c, messenger)
                sensors = inputs
                if (caps.allows("sensors.accelerometer")) {
                    io.flutter.plugin.common.EventChannel(messenger, "dev.flutterlauncher/sensors.accelerometer").setStreamHandler(inputs)
                }
                MethodChannel(messenger, "dev.flutterlauncher/host").setMethodCallHandler { request, result ->
                    val call = if (request.method == "tools.invoke")
                        io.flutter.plugin.common.MethodCall(request.argument<String>("operation") ?: "", request.argument<Any>("arguments"))
                        else request
                    if (call.method.startsWith("sensors.")) {
                        try {
                            val spec = HostOperations.get(c).describe(call.method)
                            if (spec["declaration"] == true && !caps.allows(call.method)) throw HostError("undeclared", call.method)
                            OperationSchema.arguments(spec, call.arguments as? Map<*, *> ?: emptyMap<Any, Any>())
                            result.success(inputs.handle(call))
                        } catch (e: Exception) {
                            val failure = HostError.from(e)
                            result.error(failure.code, failure.message, null)
                        }
                    } else if (!caps.allows(call.method)) result.error("undeclared", call.method, null)
                    else if (call.method in setOf("storage.read", "storage.writeBatch", "storage.delete", "config.get", "config.set")) {
                        worker.execute {
                            try {
                                val reply = ProfileStore(c).use {
                                    val storage = StorageCalls(c, it, v.profile())
                                    if (call.method == "config.get") storage.configuration(call).reply() else storage.handle(call)
                                }
                                main.post { result.success(reply) }
                            } catch (e: Exception) { main.post { result.error("storage_error", e.localizedMessage, null) } }
                        }
                    } else result.notImplemented()
                }
                if (!isPreview) {
                    val binding = AutomationBinding(c, v.project(), java.util.UUID.randomUUID().toString(),
                        "desktop", "wallpaper", screenId)
                    automation = binding
                    dev.flutterlauncher.contract.AutomationEndpoint(messenger, android.os.Process.myUid()) {
                        binding.attach(it, android.os.Process.myUid(), surfaceState().visible, offsetX, offsetY)
                    }
                }
                bridge = dev.flutterlauncher.contract.LayerBridge(c, messenger, if (isPreview) "picker" else "live", "wallpaper", v.project()) { state() }
                channel = MethodChannel(messenger, "dev.flutterlauncher/live-wallpaper").also {
                    it.setMethodCallHandler { call, result ->
                        when (call.method) {
                            "current" -> result.success(state())
                            "color", "palette", "themeColor" -> {
                                val theme = if (call.method == "themeColor") call.arguments as? Map<*, *> else null
                                val style = theme?.get("style") as? String
                                if (call.method == "themeColor" && style !in SystemPalette.styles) {
                                    result.error("invalid_argument", "Unknown theme style", null)
                                    return@setMethodCallHandler
                                }
                                val raw = when (call.method) {
                                    "themeColor" -> listOf(theme?.get("color"))
                                    "color" -> listOf(call.arguments)
                                    else -> call.arguments as? List<*>
                                }
                                if (raw == null || raw.size !in 1..3 || raw.any {
                                    (it !is Int && it !is Long) || (it as Number).toLong() !in Int.MIN_VALUE.toLong()..0xffffffffL
                                }) {
                                    result.error("invalid_argument", "Expected 1–3 ARGB colors", null)
                                    return@setMethodCallHandler
                                }
                                val next = raw.map { (it as Number).toInt() }
                                // Style changes and explicit reapplications can keep the same seed.
                                if (theme != null || reportedStyle != style || reportedPrimary != next.first() || !appliedWithGrant) {
                                    reportedPrimary = next.first()
                                    reportedStyle = style
                                    syncPrimary()
                                }
                                if (palette != next) {
                                    palette = next
                                    android.util.Log.i("FlutterPaper", "palette=${next.map { Integer.toHexString(it) }}")
                                    if (Build.VERSION.SDK_INT >= 27) notifyColorsChanged()
                                }
                                result.success(null)
                            }
                            else -> result.notImplemented()
                        }
                    }
                }
                engine.renderer.addIsDisplayingFlutterUiListener(object : FlutterUiDisplayListener {
                    override fun onFlutterUiDisplayed() {
                        if (!attached || !surfaceHolder.surface.isValid) return
                        channel?.invokeMethod("state", state())
                        android.util.Log.i("FlutterPaper", "first frame")
                        main.removeCallbacks(watchdog)
                        if (!confirmed) {
                            confirmed = true
                            if (path != null) worker.execute { WallpaperDeployment.displayed(c, v) }
                        }
                    }
                    override fun onFlutterUiNoLongerDisplayed() = Unit
                })
            }
            if (!attached) {
                engine.renderer.startRenderingToSurface(surfaceHolder.surface, false)
                attached = true
            }
            engine.settingsChannel.startMessage().setTextScaleFactor(resources.configuration.fontScale)
                .setDisplayMetrics(resources.displayMetrics).setUse24HourFormat(android.text.format.DateFormat.is24HourFormat(c))
                .setPlatformBrightness(io.flutter.embedding.engine.systemchannels.SettingsChannel.PlatformBrightness.dark).send()
            engine.updateDisplayMetrics(width.toFloat(), height.toFloat(), resources.displayMetrics.density)
            engine.renderer.surfaceChanged(width, height)
            engine.renderer.setViewportMetrics(FlutterRenderer.ViewportMetrics().also {
                it.width = width
                it.height = height
                // Match FlutterView.onSizeChanged. The default constraints are 0 x 0.
                it.minWidth = width
                it.maxWidth = width
                it.minHeight = height
                it.maxHeight = height
                it.devicePixelRatio = resources.displayMetrics.density
                it.physicalTouchSlop = android.view.ViewConfiguration.get(c).scaledTouchSlop
            })
            if (fresh) {
                val entry = if (path == null) "wallpaperMain" else OutputTargets.build(path).getString(OutputTargets.PAPER)
                android.util.Log.i("FlutterPaper", "launch $entry builtin=" + (path == null))
                engine.navigationChannel.setInitialRoute("/")
                engine.dartExecutor.executeDartEntrypoint(DartExecutor.DartEntrypoint(
                    FlutterInjector.instance().flutterLoader().findAppBundlePath(),
                    entry))
            }
            visibility(isVisible)
        }

        private fun surfaceState(requested: Boolean = isVisible) = dev.flutterlauncher.contract.WallpaperSurface(
            attached && surfaceHolder.surface.isValid, requested, width, height, resources.displayMetrics.density,
            screenId, isPreview)
        // FlutterRenderer resets its display flag on stopRenderingToSurface and
        // reports a first frame again for each new surface, even with a warm engine.
        private fun state(surface: dev.flutterlauncher.contract.WallpaperSurface = surfaceState()): Map<String, Any> {
            lastRotation = displays.getDisplay(surface.displayId)?.rotation ?: 0
            val flags = if (!isPreview && Build.VERSION.SDK_INT >= 34) wallpaperFlags else 0
            val extra = mutableMapOf<String, Any>()
            if (!isPreview) screenEvents.locked?.let { extra["keyguardLocked"] = it }
            if (flags != 0) {
                extra["isHomeWallpaper"] = flags and android.app.WallpaperManager.FLAG_SYSTEM != 0
                extra["isLockWallpaper"] = flags and android.app.WallpaperManager.FLAG_LOCK != 0
            }
            return surface.state() + extra + mapOf(
                "rotation" to lastRotation,
                "frameReady" to (surface.attached && runtime?.renderer?.isDisplayingFlutterUi == true)
            )
        }

        override fun onWallpaperFlagsChanged(which: Int) {
            channel?.invokeMethod("state", state())
        }

        override fun onCommand(action: String?, x: Int, y: Int, z: Int, extras: Bundle?,
                               resultRequested: Boolean): Bundle? {
            // Never pass Android Parcelables or arbitrary Bundles into Flutter.
            val values = mutableMapOf<String, Any>()
            if (extras != null) runCatching {
                for (key in extras.keySet()) {
                    @Suppress("DEPRECATION")
                    when (val value = extras.get(key)) {
                        is String, is Int, is Long, is Double, is Boolean -> values[key] = value
                        is Float -> values[key] = value.toDouble()
                        is android.graphics.Rect -> values[key] = listOf(value.left, value.top, value.right, value.bottom)
                    }
                }
            }
            if (action != null) channel?.invokeMethod("command", mapOf(
                "action" to action, "x" to x, "y" to y, "z" to z, "extras" to values,
                "resultRequested" to resultRequested, "preview" to isPreview,
                "elapsedNs" to SystemClock.elapsedRealtimeNanos()
            ))
            return super.onCommand(action, x, y, z, extras, resultRequested)
        }

        private fun visibility(visible: Boolean) {
            val surface = surfaceState(visible)
            automation?.update(surface.visible, offsetX, offsetY)
            sensors?.setResumed(surface.visible)
            val lifecycle = runtime?.lifecycleChannel ?: return
            android.util.Log.i("FlutterPaper", "visible=$visible attached=$attached")
            main.removeCallbacks(watchdog)
            if (surface.visible) {
                if (!appliedWithGrant) syncPrimary()
                lifecycle.aWindowIsFocused()
                lifecycle.appIsResumed()
                if (!confirmed) main.postDelayed(watchdog, 15000)
            } else lifecycle.appIsPaused()
            channel?.invokeMethod("state", state(surface))
        }
        override fun onVisibilityChanged(visible: Boolean) { visibility(visible) }
        override fun onSurfaceDestroyed(holder: SurfaceHolder) {
            if (attached) runtime?.renderer?.stopRenderingToSurface()
            attached = false
            width = 0
            height = 0
            visibility(false)
            super.onSurfaceDestroyed(holder)
        }
        override fun onTouchEvent(event: MotionEvent) {
            if (surfaceState().visible) channel?.invokeMethod("touch", mapOf("action" to event.actionMasked, "x" to event.x, "y" to event.y,
                "pointerId" to event.getPointerId(event.actionIndex), "uptimeMs" to event.eventTime,
                "receivedNs" to SystemClock.elapsedRealtimeNanos()))
        }
        override fun onOffsetsChanged(x: Float, y: Float, xs: Float, ys: Float, xp: Int, yp: Int) {
            if (xp != offsetX || yp != offsetY) {
                offsetX = xp
                offsetY = yp
                automation?.update(surfaceState().visible, xp, yp)
            }
            channel?.invokeMethod("offset", mapOf("x" to x, "y" to y, "pixelsX" to xp, "pixelsY" to yp))
        }
        override fun onZoomChanged(zoom: Float) { channel?.invokeMethod("zoom", mapOf("value" to zoom)) }
        @androidx.annotation.RequiresApi(27)
        override fun onComputeColors() = WallpaperColors(
            Color.valueOf(palette.first()),
            palette.getOrNull(1)?.let { Color.valueOf(it) },
            palette.getOrNull(2)?.let { Color.valueOf(it) }
        )
        override fun onDestroy() {
            displays.unregisterDisplayListener(this)
            engines.remove(this)
            main.removeCallbacks(submitPrimary)
            main.removeCallbacks(watchdog)
            sensors?.clear()
            sensors = null
            automation?.close()
            automation = null
            bridge?.close()
            runtime?.destroy()
            runtime = null
            super.onDestroy()
        }
    }
    private companion object { var installed = false }
}
