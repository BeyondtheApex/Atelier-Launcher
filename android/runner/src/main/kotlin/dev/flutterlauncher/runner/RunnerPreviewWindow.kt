package dev.flutterlauncher.runner

import android.app.Activity
import android.view.MotionEvent
import androidx.activity.addCallback
import dev.flutterlauncher.contract.PreviewExitGuard
import android.content.Intent
import androidx.fragment.app.FragmentActivity
import io.flutter.embedding.android.ExclusiveAppComponent
import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.res.AssetManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import io.flutter.FlutterInjector
import io.flutter.embedding.android.FlutterTextureView
import io.flutter.embedding.android.FlutterView
import io.flutter.embedding.engine.FlutterEngine
import io.flutter.embedding.engine.FlutterJNI
import io.flutter.embedding.engine.dart.DartExecutor
import dev.flutterlauncher.contract.WindowFrameMetrics
import dev.flutterlauncher.contract.EngineMetrics
import io.flutter.embedding.engine.renderer.FlutterUiDisplayListener
import io.flutter.plugin.common.MethodChannel
import io.flutter.plugin.common.EventChannel
import dev.flutterlauncher.contract.IPreviewQueries
import dev.flutterlauncher.contract.RunnerPeer
import java.io.File
import java.util.UUID

/** Only the signed Home package can launch this window. All VM inputs are private to its runner slot. */
abstract class RunnerPreviewWindow : FragmentActivity(), ExclusiveAppComponent<Activity> {
    private val aot get() = this is RunnerAotWindow || this is SecondRunnerAotWindow
    private val second get() = this is SecondRunnerJitWindow || this is SecondRunnerAotWindow
    private var engine: FlutterEngine? = null
    private var interaction = PreviewInteraction()
    private var view: FlutterView? = null
    internal var composition: PreviewComposition? = null
    private var previewQueries: dev.flutterlauncher.contract.IPreviewQueries? = null
    private var runtimeEvents: dev.flutterlauncher.contract.RuntimeLifecycle? = null
    private var windowVisible = false
    private var windowResumed = false
    private fun updateRuntime() {
        runtimeEvents?.update(windowVisible, windowResumed, engine?.renderer?.isDisplayingFlutterUi == true)
    }
    private var debug: RunnerVmSession? = null
    private var metrics: WindowFrameMetrics? = null
    private var sensors: RunnerSensors? = null
    internal fun surfaceActive(value: Boolean) { sensors?.resumed(value) }
    private var streams = emptyList<PreviewEventStream>()
    private var windowProvider: android.content.ContentProviderClient? = null
    private val exitGuard = PreviewExitGuard(this)
    private var pendingBack: MethodChannel.Result? = null
    private val main = Handler(Looper.getMainLooper())
    private var owner: android.os.IBinder? = null
    // The VM and compiler slot cannot outlive their authorizing host process, even under a system picker.
    companion object {
        private const val OVERLAY = 0x5e18
        private var current: RunnerPreviewWindow? = null

        internal fun capture(project: String, session: String): android.graphics.Bitmap? =
            current?.takeIf { !it.isFinishing && it.intent.getStringExtra("project") == project &&
                it.intent.getStringExtra("session") == session }?.engine?.renderer?.bitmap
    }
    private val ownerDeath = android.os.IBinder.DeathRecipient { android.os.Process.killProcess(android.os.Process.myPid()) }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        onBackPressedDispatcher.addCallback(this) { backFromPreview() }
        try {
            owner = intent.extras?.getBinder("windowOwner")
            owner?.linkToDeath(ownerDeath, 0)
            val project = UUID.fromString(intent.getStringExtra("project")).toString()
            val session = UUID.fromString(intent.getStringExtra("session")).toString()
            val slot = if (second) 1 else 0
            val hostUid = RunnerPeer.uid(this, RunnerPeer.HOME)
            val uri = RunnerPeer.previewWindowUri(second, session, aot)
            check(intent.data == uri && packageManager.resolveContentProvider(uri.authority!!, 0)?.applicationInfo?.uid == hostUid)
            windowProvider = checkNotNull(contentResolver.acquireContentProviderClient(uri))
            if (aot) {
                val build = requireNotNull(intent.getStringExtra("build"))
                val work = RunnerCandidates(this, project).directory(build, true)
                startEngine(work, project, session, hostUid, savedInstanceState)
            } else {
                val work = noBackupFilesDir.resolve("jit-sessions/$slot/$project")
                check(work.resolve("session").readText() == session) { "preview_unavailable" }
                startEngine(work, project, session, hostUid, savedInstanceState)
            }
        } catch (failure: Exception) { fail(failure) }
    }

    private fun fail(failure: Exception) {
        android.util.Log.e("RunnerPreviewWindow", "Cannot start preview", failure)
        finish()
    }

    private fun startEngine(work: File, project: String, session: String, hostUid: Int, savedInstanceState: Bundle?) {
        try {
            val assets = work.resolve("assets.apk")
            val artifact = work.resolve(if (aot) "libapp.so" else "initial.dill")
            check(artifact.isFile && assets.isFile && assets.setReadOnly()) { "preview_unavailable" }
            val socket = work.parentFile!!.resolve("vm.sock")
            val retained = lastCustomNonConfigurationInstance as? Retained
            if (retained != null) {
                check(retained.project == project && retained.session == session)
                val runtime = retained.runtime
                engine = runtime
                previewQueries = retained.previewQueries
                runtimeEvents = retained.runtimeEvents
                metrics = retained.metrics
                debug = retained.debug
                streams = retained.streams
                sensors = retained.sensors
                interaction = retained.interaction
                runtime.activityControlSurface.attachToActivity(this, lifecycle)
                runtime.activityControlSurface.onRestoreInstanceState(savedInstanceState?.getBundle("plugins"))
                retained.metrics.start(window)
                attachView(runtime)
                if (!aot && debug == null) attachDebug(project, session, socket, SystemClock.elapsedRealtime() + 30000)
                return
            }
            installRunnerEngine(this, assets, artifact, socket, aot)
            val runtime = FlutterEngine(applicationContext, emptyArray(), false)
            engine = runtime
            registerRunnerPlugins(runtime)
            runtime.activityControlSurface.attachToActivity(this, lifecycle)
            runtime.activityControlSurface.onRestoreInstanceState(savedInstanceState?.getBundle("plugins"))
            val telemetry = EngineMetrics(session)
            intent.extras?.getBinder("queries")?.let { binder ->
                val messenger = runtime.dartExecutor.binaryMessenger

                val peer = IPreviewQueries.Stub.asInterface(binder)
                previewQueries = peer
                runtime.platformViewsController.registry.registerViewFactory("dev.flutterlauncher/widget", RunnerWidgetView(peer))
                val sensorBridge = RunnerSensors(messenger, peer, hostUid)
                sensors = sensorBridge
                val display = runtime.plugins.get(com.ajinasokan.flutterdisplaymode.DisplayModePlugin::class.java)
                    as? com.ajinasokan.flutterdisplaymode.DisplayModePlugin
                val channels = listOf("apps.watch", "shortcuts.watch", "calendar.watch", "storage.watch", "config.watch", "wallpaper.watch", "widgets.watch").map { operation ->
                    PreviewEventStream(peer, hostUid, operation).also {
                        EventChannel(messenger, "dev.flutterlauncher/$operation").setStreamHandler(it)
                    }
                }
                streams = channels
                val events = dev.flutterlauncher.contract.RuntimeLifecycle(session)
                runtimeEvents = events
                EventChannel(messenger, "dev.flutterlauncher/runtime.lifecycle").setStreamHandler(events)
                installPreviewQueries(cacheDir, messenger, binder, interaction, hostUid, sensorBridge, display, telemetry) {
                    buildList {
                        channels.filter { it.listening }.forEach { add(it.operation) }
                        if (events.listening) add("runtime.lifecycle")
                        if (sensorBridge.accelerometerListening) add("sensors.accelerometer")
                    }
                }
            }
            metrics = telemetry
            telemetry.launch(if (aot) "aotPreview" else "jitPreview", 0)
            telemetry.start(window)
            runtime.renderer.addIsDisplayingFlutterUiListener(object : FlutterUiDisplayListener {
                override fun onFlutterUiDisplayed() = telemetry.displayed()
                override fun onFlutterUiNoLongerDisplayed() = Unit
            })
            MethodChannel(runtime.dartExecutor.binaryMessenger, "dev.flutterlauncher/frame-timings").setMethodCallHandler { call, result ->
                val values = call.arguments as? LongArray
                when {
                    call.method != "sample" -> result.notImplemented()
                    values == null -> result.error("invalid_argument", "Expected frame timings", null)
                    else -> try { telemetry.flutterTimings(values); result.success(null) }
                    catch (e: IllegalArgumentException) { result.error("invalid_argument", e.message, null) }
                }
            }
            MethodChannel(runtime.dartExecutor.binaryMessenger, "dev.flutterlauncher/preview-window").setMethodCallHandler { call, result ->
                if (call.method == "isPreview") result.success(true) else result.notImplemented()
            }
            attachView(runtime)
            runtime.navigationChannel.setInitialRoute("/")
            runtime.dartExecutor.executeDartEntrypoint(DartExecutor.DartEntrypoint(
                FlutterInjector.instance().flutterLoader().findAppBundlePath(), requireNotNull(intent.getStringExtra("dartEntry"))))
            if (lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.RESUMED)) runtime.lifecycleChannel.appIsResumed()
            if (!aot) attachDebug(project, session, socket, SystemClock.elapsedRealtime() + 30000)
        } catch (error: Exception) {
            android.util.Log.e("RunnerJitWindow", "Cannot start preview", error)
            finish()
        }
    }

    private fun attachView(runtime: FlutterEngine) {
        interaction.window = this
        val screen = FlutterView(this, FlutterTextureView(this).apply { isOpaque = false })
        view = screen
        current = this
        setContentView(screen)
        composition = PreviewComposition(this, screen, runtime)
        @Suppress("DEPRECATION")
        val tools = intent.getParcelableExtra<android.app.PendingIntent>("tools")
        if (tools?.creatorPackage == RunnerPeer.HOME) {
            dock = PreviewDock(this, tools, ::openOverlay)
        }
        runtime.renderer.addIsDisplayingFlutterUiListener(windowFrames)
        screen.attachToFlutterEngine(runtime)
    }

    private fun backFromPreview() {
        val runtime = engine
        if (runtime == null || !runtime.renderer.isDisplayingFlutterUi) {
            exitGuard.back(::finish)
            return
        }
        if (pendingBack != null) return
        val reply = object : MethodChannel.Result {
            private fun complete(handled: Boolean) {
                if (pendingBack !== this) return
                pendingBack = null
                if (handled) exitGuard.reset() else exitGuard.back(::finish)
            }
            override fun success(result: Any?) = complete(result == true)
            override fun notImplemented() = complete(false)
            override fun error(code: String, message: String?, details: Any?) = complete(false)
        }
        pendingBack = reply
        runtime.navigationChannel.channel.invokeMethod("popRoute", null, reply)
    }

    override fun dispatchTouchEvent(event: MotionEvent): Boolean {
        composition?.touch(event)
        if (event.actionMasked == MotionEvent.ACTION_UP) exitGuard.reset()
        return super.dispatchTouchEvent(event)
    }

    private var dock: PreviewDock? = null
    private var openingOverlay = false

    private fun openOverlay(action: android.app.PendingIntent) {
        if (action.creatorPackage != RunnerPeer.HOME || openingOverlay) return
        try {
            val options = android.app.ActivityOptions.makeBasic()
            if (android.os.Build.VERSION.SDK_INT >= 34) options.pendingIntentBackgroundActivityStartMode =
                android.app.ActivityOptions.MODE_BACKGROUND_ACTIVITY_START_ALLOWED
            openingOverlay = true
            startIntentSenderForResult(action.intentSender, OVERLAY, null, 0, 0, 0, options.toBundle())
        } catch (_: android.content.IntentSender.SendIntentException) {
            openingOverlay = false
            dock?.refresh()
        }
    }

    private val windowFrames = object : FlutterUiDisplayListener {
        override fun onFlutterUiDisplayed() = updateRuntime()
        override fun onFlutterUiNoLongerDisplayed() = updateRuntime()
    }

    private data class Retained(val project: String, val session: String, val runtime: FlutterEngine,
                                val metrics: WindowFrameMetrics, val debug: RunnerVmSession?,
                                val streams: List<PreviewEventStream>, val interaction: PreviewInteraction, val sensors: RunnerSensors?,
                                val runtimeEvents: dev.flutterlauncher.contract.RuntimeLifecycle?,
                                val previewQueries: dev.flutterlauncher.contract.IPreviewQueries?)

    @Deprecated("Activity non-configuration instance")
    override fun onRetainCustomNonConfigurationInstance(): Any? {
        val runtime = engine ?: return null
        return Retained(requireNotNull(intent.getStringExtra("project")), requireNotNull(intent.getStringExtra("session")),
            runtime, requireNotNull(metrics), debug, streams, interaction, sensors, runtimeEvents, previewQueries)
    }

    private fun attachDebug(project: String, session: String, socket: File, deadline: Long) {
        val uri = FlutterJNI.getVMServiceUri()
        if (engine == null) return
        if (uri != null) debug = RunnerVmSession(project, session, socket, uri, metrics)
        else if (SystemClock.elapsedRealtime() < deadline && !isFinishing) main.postDelayed({
            attachDebug(project, session, socket, deadline)
        }, 100)
    }

    override fun getAppComponent(): Activity = this
    override fun detachFromFlutterEngine() { finish() }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        engine?.activityControlSurface?.onNewIntent(intent)
    }
    @Deprecated("Forwarding Android Activity results to Flutter plugins")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == OVERLAY) openingOverlay = false
        else if (requestCode == PreviewInteraction.REQUEST) interaction.result(resultCode, data)
        else engine?.activityControlSurface?.onActivityResult(requestCode, resultCode, data)
    }
    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        engine?.activityControlSurface?.onRequestPermissionsResult(requestCode, permissions, grantResults)
    }
    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putBundle("plugins", Bundle().also { engine?.activityControlSurface?.onSaveInstanceState(it) })
    }
    override fun onUserLeaveHint() {
        super.onUserLeaveHint()
        engine?.activityControlSurface?.onUserLeaveHint()
    }

    override fun onStart() {
        super.onStart()
        windowVisible = true
        updateRuntime()
    }
    override fun onResume() {
        super.onResume()
        windowResumed = true
        updateRuntime()
        metrics?.returning()
        if (composition == null) sensors?.resumed(true)
        streams.forEach { it.setResumed(true) }
        engine?.lifecycleChannel?.appIsResumed()
        composition?.active(true)
    }
    override fun onPause() {
        try { previewQueries?.pauseHaptics(dev.flutterlauncher.contract.IRunner.PROTOCOL_VERSION) } catch (_: android.os.RemoteException) { }
        pendingBack = null
        exitGuard.reset()
        windowResumed = false
        updateRuntime()
        metrics?.paused()
        if (!openingOverlay) pauseSubscriptions()
        engine?.lifecycleChannel?.appIsInactive()
        super.onPause()
    }
    private fun pauseSubscriptions() {
        if (composition == null) sensors?.resumed(false)
        streams.forEach { it.setResumed(false) }
    }

    override fun onStop() {
        if (openingOverlay) pauseSubscriptions()
        windowVisible = false
        updateRuntime()
        engine?.lifecycleChannel?.appIsPaused()
        composition?.active(false)
        super.onStop()
    }
    override fun onWindowFocusChanged(focused: Boolean) {
        super.onWindowFocusChanged(focused)
        if (focused) openingOverlay = false
        engine?.lifecycleChannel?.let { if (focused) it.aWindowIsFocused() else it.noWindowsAreFocused() }
    }
    override fun onDestroy() {
        if (current === this) current = null
        dock?.close()
        composition?.close()
        owner?.let { runCatching { it.unlinkToDeath(ownerDeath, 0) } }
        main.removeCallbacksAndMessages(null)
        metrics?.stop(window)
        engine?.renderer?.removeIsDisplayingFlutterUiListener(windowFrames)
        view?.detachFromFlutterEngine()
        interaction.window = null
        if (isChangingConfigurations) {
            engine?.activityControlSurface?.detachFromActivityForConfigChanges()
        } else {
            interaction.finish("preview_unavailable", "预览窗口已关闭")
            runtimeEvents?.close()
            streams.forEach { it.onCancel(null) }
            sensors?.close()
            debug?.close()
            engine?.lifecycleChannel?.appIsDetached()
            engine?.activityControlSurface?.detachFromActivity()
            engine?.destroy()
        }
        windowProvider?.close()
        super.onDestroy()
        // Flutter caches its VM and JNI loader process-wide. Each slot has a dedicated process.
        if (isFinishing && engine != null) main.post { android.os.Process.killProcess(android.os.Process.myPid()) }
    }
}

class RunnerJitWindow : RunnerPreviewWindow()
class SecondRunnerJitWindow : RunnerPreviewWindow()
class RunnerAotWindow : RunnerPreviewWindow()
class SecondRunnerAotWindow : RunnerPreviewWindow()
