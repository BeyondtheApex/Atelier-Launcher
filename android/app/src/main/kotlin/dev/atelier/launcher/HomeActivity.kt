package dev.atelier.launcher

import android.annotation.SuppressLint
import dev.flutterlauncher.contract.RuntimeLifecycle

import dev.flutterlauncher.contract.EngineMetrics
import dev.flutterlauncher.contract.WidgetTouchFactory

import android.content.ActivityNotFoundException
import android.content.ComponentCallbacks2
import android.content.Intent
import android.content.res.Configuration
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.KeyEvent
import android.view.View
import android.view.WindowManager
import android.widget.Toast
import io.flutter.embedding.android.FlutterFragment
import io.flutter.embedding.android.FlutterFragmentActivity
import io.flutter.embedding.android.FlutterSurfaceView
import io.flutter.embedding.android.RenderMode
import io.flutter.embedding.android.TransparencyMode
import io.flutter.embedding.engine.renderer.FlutterUiDisplayListener
import io.flutter.embedding.android.FlutterActivityLaunchConfigs.BackgroundMode
import io.flutter.embedding.engine.FlutterEngine
import io.flutter.plugin.common.MethodCall
import io.flutter.plugin.common.MethodChannel
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.util.concurrent.Callable
import java.util.concurrent.Executor
import java.util.concurrent.Executors

// The embedding sends a blanket VM + Dart memory warning for every level
// >= RUNNING_LOW, including UI_HIDDEN. Keep the ordinary hide notification
// for native resources without unloading the warm desktop on every app launch.
internal inline fun routeDesktopTrim(level: Int, hidden: () -> Unit, forward: (Int) -> Unit) {
    if (level == ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN) hidden() else forward(level)
}

/** The installed Home owns trusted AOT, system authority and the user's active desktop. */
class HomeActivity : FlutterFragmentActivity(), FlutterUiDisplayListener {
    companion object {
        @JvmStatic private var processVersion: DesktopDeployment.Version? = null
        @JvmStatic private var projectAssetsInstalled = false
        private var wallpaperRenderer: java.lang.ref.WeakReference<HomeActivity>? = null

        internal fun wallpaperFrame(project: String): android.graphics.Bitmap? =
            wallpaperRenderer?.get()?.takeIf { it.attached && it.projectId() == project }
                ?.flutterEngine?.renderer?.bitmap
        private const val WALLPAPER_REQUEST = 7711
        private const val UNINSTALL_REQUEST = 7712

        @JvmStatic fun homeIntent(context: android.content.Context) =
            Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME).setClass(context, HomeActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    }

    private val main = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadExecutor()
    private val iconWorker = Executors.newSingleThreadExecutor { Thread(it, "shell-icons") }
    private val photoWorker = Executors.newSingleThreadExecutor { Thread(it, "wallpaper-render") }
    private val assetWorker = Executors.newSingleThreadExecutor { Thread(it, "shell-assets") }
    private val databaseWorker = Executors.newSingleThreadExecutor { Thread(it, "shell-sql") }
    private var store: ProfileStore? = null
    private var apps: AppCatalog? = null
    private var profile: String? = null
    private var boot: DesktopDeployment.Version? = null
    private var firstFrame = false
    private var visible = false
    private var resumed = false
    private var resumedBefore = false
    private var attached = false
    private var capabilities = ShellCapabilities()
    private var streams: EngineStreams? = null
    private var gateway: ShellGateway? = null
    private var haptics: EngineHaptics? = null
    private var widgets: DesktopWidgets? = null
    private var savedWidgetRequest: Bundle? = null
    private var pinnedShortcuts: PinnedShortcuts? = null
    private var shortcutPin: ShortcutPinConfirmation? = null
    private var storage: StorageCalls? = null
    private var databases: ScopedDatabases? = null
    private var assetCalls: AssetCalls? = null
    private var storageEvents: StorageEvents? = null
    private var sensors: MotionSensors? = null
    private var calendarChanges: CalendarChanges? = null
    private var methods: MethodChannel? = null
    private var frameTimings: MethodChannel? = null
    private var wallpaperRequest: MethodChannel.Result? = null
    private var uninstallRequest: MethodChannel.Result? = null
    private var studioConfig: Configuration? = null
    private var wallpaperRequestGeneration = 0
    private val homeRole = HomeRole()
    private val runtimeLifecycle = RuntimeLifecycle()
    @JvmField internal val metrics = EngineMetrics(runtimeLifecycle.session())

    private val recoverMissingFrame = Runnable {
        val version = boot
        if (version != null && version.project() != ProfileStore.BUILTIN && !firstFrame && !isFinishing)
            startActivity(Intent(this, RecoveryActivity::class.java))
    }

    private val engineLifecycle = object : FlutterEngine.EngineLifecycleListener {
        override fun onPreEngineRestart() {
            layerBridge?.resetBuffers()
            streams?.cancelListeners()
            sensors?.clear()
        }
        override fun onEngineWillDestroy() { sensors?.clear() }
    }

    private var linkedPlugins: LinkedPlugins? = null

    fun aotAssets(): java.nio.file.Path? {
        val version = boot ?: return null
        if (version.project() == ProfileStore.BUILTIN) return null
        return FormalBuilds.directory(this, version.project(), version.build()).resolve(ProjectAssets.FILENAME)
    }

    override fun setTaskDescription(value: android.app.ActivityManager.TaskDescription) {
        super.setTaskDescription(AgentOverlay.taskDescription(this, value))
    }

    override fun onCreate(state: Bundle?) {
        savedWidgetRequest = state?.getBundle("widgetRequest")
        val database = ProfileStore(applicationContext)
        store = database
        var process = processVersion
        if (process == null) {
            process = DesktopDeployment.begin(database, true)
            processVersion = process
        }
        boot = process
        val active = DesktopDeployment.get(database.readableDatabase, "active")
        metrics.launch(when {
            active != null && !process.sameCode(active) -> "activation"
            active != null && !process.profile().equals(active.profile()) -> "profileSwitch"
            state != null -> "recreation"
            else -> "coldHome"
        }, 0)
        capabilities = if (process.project() == ProfileStore.BUILTIN) ShellCapabilities.builtin(this)
        else {
            val artifact = FormalBuilds.directory(this, process.project(), process.build()).resolve("libapp.so")
            ShellCapabilities.load(artifact.resolveSibling("declarations.json"))
        }
        val archive = aotAssets()
        if (archive != null && !projectAssetsInstalled) {
            try {
                val resources = ProjectAssets.open(this, archive)
                io.flutter.FlutterInjector.setInstance(io.flutter.FlutterInjector.Builder()
                    .setFlutterJNIFactory(object : io.flutter.embedding.engine.FlutterJNI.Factory() {
                        override fun provideFlutterJNI() = ProjectFlutterJNI(resources)
                    }).build())
                projectAssetsInstalled = true
            } catch (failure: IOException) {
                throw IllegalStateException(getString(R.string.ui_could_not_load_desktop_assets), failure)
            }
        }
        var saved = state
        if (process.project().isNotEmpty() && saved != null && saved.containsKey("desktopProfile") &&
            (process.profile() != saved.getString("desktopProfile") || process.build() != saved.getString("desktopBuild"))) saved = null
        super.onCreate(saved)
        // Supply AppCompat biometric dialog attributes while retaining the desktop theme.
        theme.applyStyle(R.style.DesktopBiometricTheme, false)
    }

    override fun onFlutterUiNoLongerDisplayed() = Unit

    override fun onFlutterUiDisplayed() {
        if (android.os.Build.VERSION.SDK_INT >= 29) reportFullyDrawn()
        firstFrame = true
        metrics.displayed()
        runtimeLifecycle.update(visible, resumed, firstFrame)
        main.removeCallbacks(recoverMissingFrame)
        confirmDisplayedVersion()
    }

    private fun confirmDisplayedVersion() {
        val version = boot ?: return
        if (firstFrame && version == processVersion && version.profile() == profile) store?.let {
            DesktopDeployment.confirm(it.writableDatabase, version)
            worker.execute { ProfileTheme.apply(applicationContext) }
        }
    }

    fun currentAgentFrame(project: String): Map<String, Any> {
        val engine = flutterEngine ?: throw HostError("preview_unavailable", getString(R.string.agent_no_frame))
        if (agentScope().project != project) throw HostError("preview_unavailable", getString(R.string.agent_no_frame))
        return PreviewCapture.save(this, project, engine, 1280, runtimeLifecycle.session())
    }

    internal fun agentScope() = AgentOverlay.scope(this, projectId(), requireNotNull(profile), AgentOverlay.Mode.DESKTOP)
    fun projectId() = requireNotNull(boot).project()
    fun allows(operation: String) = capabilities.allows(operation)

    class DesktopFragment : FlutterFragment() {
        override fun onTrimMemory(level: Int) {
            // FlutterFragment also registers as a ComponentCallbacks2 itself.
            // Filtering only the Activity would miss that delivery path.
            routeDesktopTrim(level, hidden = {
                if (isAdded) flutterEngine?.let { engine ->
                    engine.renderer.onTrimMemory(level)
                    engine.platformViewsController.onTrimMemory(level)
                }
            }, forward = { super.onTrimMemory(it) })
        }

        override fun onFlutterSurfaceViewCreated(flutterSurfaceView: FlutterSurfaceView) {
            // Retain the transparent pixel format for live wallpaper, but let the
            // activity draw its native controls (including FloatingDock) above Flutter.
            flutterSurfaceView.setZOrderOnTop(false)
        }
    }

    override fun getRenderMode() = RenderMode.surface

    override fun createFlutterFragment(): FlutterFragment =
        FlutterFragment.NewEngineFragmentBuilder(DesktopFragment::class.java)
            .dartEntrypoint(requireNotNull(boot).let {
                if (it.project() == ProfileStore.BUILTIN) "main"
                else OutputTargets.build(FormalBuilds.directory(this, it.project(), it.build())).getString(OutputTargets.HOME)
            })
            .flutterEngineFlags(desktopEngineFlags())
            .renderMode(renderMode)
            .transparencyMode(TransparencyMode.transparent)
            .shouldDelayFirstAndroidViewDraw(true)
            .shouldAttachEngineToActivity(true)
            .shouldAutomaticallyHandleOnBackPressed(true)
            .handleDeeplinking(shouldHandleDeeplinking())
            .build()

    private fun desktopEngineFlags(): List<String> {
        val version = boot ?: return emptyList()
        if (version.project() == ProfileStore.BUILTIN) return emptyList()
        val artifact = FormalBuilds.directory(this, version.project(), version.build()).resolve("libapp.so")
        return listOf("--aot-shared-library-name=$artifact")
    }

    override fun onSaveInstanceState(state: Bundle) {
        super.onSaveInstanceState(state)
        boot?.let {
            state.putString("desktopProfile", it.profile())
            state.putString("desktopBuild", it.build())
        }
        widgets?.saveRequest()?.let { state.putBundle("widgetRequest", it) }
    }

    override fun getBackgroundMode() = BackgroundMode.transparent

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        val version = boot
        if (methods != null && version != null && version == processVersion && Intent.ACTION_MAIN == intent.action &&
            intent.hasCategory(Intent.CATEGORY_HOME)) {
            metrics.returning()
            methods?.invokeMethod("home.pressed", null)
        }
    }

    @SuppressLint("RestrictedApi")
    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.action == KeyEvent.ACTION_DOWN && !event.isSystem && currentFocus == null)
            findViewById<View>(FlutterFragment.FLUTTER_VIEW_ID)?.requestFocus()
        return super.dispatchKeyEvent(event)
    }

    override fun onConfigurationChanged(configuration: Configuration) {
        super.onConfigurationChanged(configuration)
        val changes = studioConfig?.diff(configuration) ?: -1
        studioConfig = Configuration(configuration)
        if (changes and (android.content.pm.ActivityInfo.CONFIG_UI_MODE or android.content.pm.ActivityInfo.CONFIG_LOCALE or
                android.content.pm.ActivityInfo.CONFIG_FONT_SCALE) != 0) AgentOverlay.configurationChanged(this)
        apps?.configurationChanged(configuration)
    }

    private var folioHealth: FolioHealth? = null
    private val playback by lazy { DesktopPlayback(this) }
    private var screenEvents: ScreenEvents? = null
    private var layerBridge: dev.flutterlauncher.contract.LayerBridge? = null

    private var automation: AutomationBinding? = null
    override fun configureFlutterEngine(engine: FlutterEngine) {
        run {
            val binding = AutomationBinding(applicationContext, projectId(), runtimeLifecycle.session(), "desktop", "launcher", windowManager.defaultDisplay.displayId)
            automation = binding
            dev.flutterlauncher.contract.AutomationEndpoint(engine.dartExecutor.binaryMessenger, android.os.Process.myUid()) {
                binding.attach(it, android.os.Process.myUid(),
                    window.attributes.flags and WindowManager.LayoutParams.FLAG_SHOW_WALLPAPER != 0)
            }
        }
        layerBridge = dev.flutterlauncher.contract.LayerBridge(this, engine.dartExecutor.binaryMessenger, "live", "launcher", projectId()) {
            buildMap {
                put("visible", resumed)
                put("width", window.decorView.width)
                put("height", window.decorView.height)
                if (projectId() == ProfileStore.BUILTIN && android.os.Build.MANUFACTURER.equals("samsung", true)) {
                    put("folioSamsung", true)
                }
            }
        }
        super.configureFlutterEngine(engine)
        val live = MethodChannel(engine.dartExecutor.binaryMessenger, "dev.flutterlauncher/live-wallpaper")
        screenEvents = ScreenEvents(this) { live.invokeMethod("screen", it) }
        wallpaperRenderer = java.lang.ref.WeakReference(this)
        val store = this.store ?: ProfileStore(applicationContext).also { store = it }
        val profile = requireNotNull(boot).profile()
        this.profile = profile
        CommonProfiles.ensure(store, projectId())
        storage = StorageCalls(this, store, profile)
        databases = ScopedDatabases(this, profile)
        assetCalls = AssetCalls(this, profile, projectId()) { result, task -> background(assetWorker, result, task) }
        pinnedShortcuts = PinnedShortcuts(this, store, profile)
        shortcutPin = ShortcutPinConfirmation(this, store, profile, pinnedShortcuts!!, worker)
        val widgets = DesktopWidgets(this, store, profile, 301, ::allows)
        this.widgets = widgets
        engine.platformViewsController.registry.registerViewFactory(
            DesktopWidgets.VIEW, WidgetTouchFactory(widgets, engine.renderer, engine.dartExecutor.binaryMessenger)
        )
        syncWallpaper()
        val apps = AppCatalog(applicationContext, AppNames(this, store.values(), profile), IconSets(store, profile))
        this.apps = apps
        val messenger = engine.dartExecutor.binaryMessenger
        if (projectId() == ProfileStore.BUILTIN) folioHealth = FolioHealth(this, messenger)
        // Use the same ICU buckets for user-created folder names and app labels.
        MethodChannel(messenger, "dev.flutterlauncher/folio-index").setMethodCallHandler { call, result ->
            val label = call.arguments as? String
            if (call.method != "initial" || label == null || label.length > 64) {
                result.notImplemented()
            } else background(result) {
                val index = android.icu.text.AlphabeticIndex<String>(resources.configuration.locales[0])
                    .addLabels(java.util.Locale.ENGLISH).buildImmutableIndex()
                val bucket = index.getBucket(index.getBucketIndex(label))
                if (bucket.labelType == android.icu.text.AlphabeticIndex.Bucket.LabelType.NORMAL) bucket.label else "#"
            }
        }
        frameTimings = MethodChannel(messenger, "dev.flutterlauncher/frame-timings").also { channel ->
            channel.setMethodCallHandler { call, result ->
                if (call.method != "sample") result.notImplemented()
                else if (call.arguments !is LongArray) result.error("invalid_argument", getString(R.string.ui_frame_sampling_requires_an_integer_array), null)
                else try {
                    metrics.flutterTimings(call.arguments as LongArray)
                    result.success(null)
                } catch (failure: IllegalArgumentException) { result.error("invalid_argument", failure.message, null) }
            }
        }
        methods = MethodChannel(messenger, "dev.flutterlauncher/host")
        storageEvents = StorageEvents(this, profile, apps::directoryChanged, apps::scheduleShortcutRefresh) {
            syncWallpaper()
            worker.execute { ProfileTheme.apply(applicationContext) }
            widgets.changes.changed(null)
            methods?.invokeMethod("config.changed", null)
        }
        val sensors = MotionSensors(applicationContext, messenger)
        this.sensors = sensors
        val calendar = CalendarChanges(applicationContext, null) { outcome -> gateway?.recordStreamAccess("calendar.watch", outcome) }
        calendarChanges = calendar
        attached = true
        val gateway = ShellGateway(this, worker, projectId(), profile, capabilities, metrics) { call, result -> handle(call, result) }
        this.gateway = gateway
        widgets.restoreRequest(savedWidgetRequest, gateway)
        savedWidgetRequest = null
        val linked = LinkedPlugins(engine, gateway)
        this.linkedPlugins = linked
        haptics = EngineHaptics(this) { resumed }
        methods?.setMethodCallHandler(gateway::handle)
        val streams = EngineStreams(messenger, gateway::allowsStream)
        this.streams = streams
        streams.register("battery.watch", BatteryEvents(this))
        streams.register("media.watch", playback)
        streams.register("apps.watch", apps)
        streams.register("shortcuts.watch", apps.shortcutUpdates)
        streams.register("widgets.watch", widgets.changes)
        streams.register("wallpaper.watch", storageEvents!!.wallpaper)
        streams.register("storage.watch", storageEvents!!.storage)
        streams.register("config.watch", storageEvents!!.config)
        streams.register("sensors.accelerometer", sensors)
        streams.register("runtime.lifecycle", runtimeLifecycle)
        streams.register("calendar.watch", calendar)
        engine.addEngineLifecycleListener(engineLifecycle)
    }

    private fun handle(call: MethodCall, result: MethodChannel.Result) {
        if (assetCalls?.handle(call, result) == true) return
        if (call.method.startsWith("metrics.") && call.argument<String>("session")?.let { it != metrics.session } == true)
            throw HostError("invalid_scope", "指标属于当前引擎会话")
        val widgets = requireNotNull(this.widgets)
        val sensors = requireNotNull(this.sensors)
        val apps = requireNotNull(this.apps)
        val storage = requireNotNull(this.storage)
        val databases = requireNotNull(this.databases)
        when (call.method) {
            "haptics.capabilities" -> result.success(haptics?.capabilities())
            "haptics.feedback" -> result.success(haptics?.feedback(call))
            "haptics.play" -> result.success(haptics?.play(call))
            "haptics.playPredefined" -> result.success(haptics?.predefined(call))
            "haptics.cancel" -> result.success(haptics?.cancel(requireNotNull(call.argument<String>("handle"))))
            "metrics.frames" -> result.success(metrics.frames())
            "metrics.apiCalls" -> result.success(metrics.apiCalls())
            "metrics.subscriptions" -> result.success(mapOf("session" to metrics.session, "channels" to streams?.activeOperations(),
                "sensorHandles" to sensors.handleCount(), "hardwareSensors" to sensors.hardwareCount(),
                "calendarObserver" to calendarChanges?.observing()))
            "metrics.startup" -> {
                val snapshot = metrics.startup()
                val archive = aotAssets()
                if (archive == null) result.success(snapshot)
                else background(result) {
                    val manifest = org.json.JSONObject(archive.resolveSibling(BuildManifest.NAME).toFile().readText())
                    if (manifest.has("compileMicros")) snapshot["compileMicros"] = manifest.getLong("compileMicros")
                    snapshot
                }
            }
            "media.openSettings" -> { playback.settings(); result.success(null) }
            "media.artwork" -> background(iconWorker, result,
                playback.artwork(requireNotNull(call.argument<Number>("coverVersion")).toLong()))
            "media.control" -> {
                playback.control(requireNotNull(call.argument<String>("action")), call.argument<Number>("position")?.toLong(),
                    call.argument<Number>("trackVersion")?.toLong())
                result.success(null)
            }
            "wallpaper.openLive" -> {
                val live = store?.let { PaperPolicy.effective(it, requireNotNull(boot)) }
                WallpaperDeployment.open(this, builtin = live?.builtin ?: (projectId() == ProfileStore.BUILTIN)) {
                    if (live != null) PaperPolicy.checkAfterPicker(this, live)
                }
                result.success(null)
            }
            "home.status" -> background(result) { HomeRole.status(this) }
            "home.requestRole" -> homeRole.request(this, resumed, result)
            "widgets.providers" -> background(result) { widgets.providers() }
            "widgets.list", "widgets.bind", "widgets.configure", "widgets.attachView", "widgets.move", "widgets.resize", "widgets.release" -> widgets.handle(call, result)
            "sensors.list" -> background(result) { sensors.list() }
            "sensors.subscribe", "sensors.configure", "sensors.status", "sensors.events", "sensors.unsubscribe" ->
                result.success(sensors.handle(call))
            "apps.list" -> background(result) { apps.list() }
            "shortcuts.handlePin" -> shortcutPin?.show(result::success) { code, message -> result.error(code, message, null) }
            "shortcuts.placements" -> background(result) { pinnedShortcuts?.list() }
            "shortcuts.placementIcon" -> background(result) { pinnedShortcuts?.icon(requireNotNull(call.argument<String>("handle"))) }
            "shortcuts.openPlacement" -> background(result) { pinnedShortcuts?.launch(requireNotNull(call.argument<String>("handle"))); null }
            "shortcuts.removePlacement" -> background(result) { pinnedShortcuts?.remove(requireNotNull(call.argument<String>("handle"))); null }
            "shortcuts.list" -> background(result) { apps.shortcuts.list(AppCatalog.component(requireNotNull(call.argument<String>("component"))), apps.profile(serial(call))) }
            "shortcuts.launch" -> background(result) { apps.shortcuts.launch(AppCatalog.component(requireNotNull(call.argument<String>("component"))), apps.profile(serial(call)), requireNotNull(call.argument<String>("id"))); null }
            "apps.profiles" -> background(result) { apps.profiles() }
            "apps.setNames" -> background(result) {
                apps.setNames(requireNotNull(call.argument<String>("component")), serial(call),
                    requireNotNull(call.argument<String>("displayName")), requireNotNull(call.argument<List<String>>("aliases")),
                    call.argument<Map<String, Any>>("icon"))
                null
            }
            "icons.listPacks" -> background(result) { apps.packs.list() }
            "icons.revisions" -> background(result) { apps.revisions(requireNotNull(call.argument<List<Map<String, Any>>>("entries"))) }
            "icons.layers" -> background(iconWorker, result) { apps.layers(requireNotNull(call.argument<List<Map<String, Any>>>("entries")), requireNotNull(call.argument<Number>("pixels")).toLong()) }
            "apps.icon", "icons.resolve" -> background(iconWorker, result) { apps.icon(
                requireNotNull(call.argument<String>("component")), serial(call), call.argument<Map<String, Any>>("icon")) }
            "apps.requestUninstall" -> requestUninstall(call, result)
            "apps.launch", "apps.details" -> try {
                val component = requireNotNull(call.argument<String>("component"))
                if (call.method == "apps.details") apps.details(component, serial(call))
                else apps.launch(component, serial(call))
                result.success(null)
            } catch (error: RuntimeException) { result.error("app_unavailable", error.message, null) }
            "wallpaper.setLocal", "wallpaper.applyToSystem" -> {
                val local = call.method == "wallpaper.setLocal"
                val adjustments = call.arguments as? Map<*, *>
                if (local && !adjustments.isNullOrEmpty()) { background(result) { storage.handle(call) }; return }
                if (wallpaperRequest != null) throw HostError("busy", getString(R.string.ui_wallpaper_picker_already_open))
                startActivityForResult(WallpaperActivity.intent(this, projectId(), requireNotNull(profile), if (local) "select" else "publish"), WALLPAPER_REQUEST)
                wallpaperRequest = result
            }
            "wallpaper.openSystemPicker" -> try {
                startActivity(Intent(Intent.ACTION_SET_WALLPAPER))
                result.success(null)
            } catch (_: ActivityNotFoundException) { throw HostError("unsupported", getString(R.string.ui_no_wallpaper_picker_available)) }
            "storage.openDatabase", "storage.query", "storage.transaction", "storage.closeDatabase" -> background(databaseWorker, result) { databases.handle(call) }
            "wallpaper.colors" -> background(result) { storage.wallpaper.colors() }
            "config.get" -> readConfiguration(call, result)
            "wallpaper.get", "wallpaper.watch", "wallpaper.setMode", "config.set", "config.watch", "storage.read", "storage.writeBatch", "storage.delete", "storage.watch" ->
                background(result) { storage.handle(call) }
            "manager.open" -> { startActivity(Intent(this, ManagerActivity::class.java)); result.success(null) }
            else -> requireNotNull(linkedPlugins).handle(call, result)
        }
    }

    private fun serial(call: MethodCall): Long = call.argument<Number>("profile")?.toLong() ?: throw IllegalArgumentException("Missing Android profile")

    private fun requestUninstall(call: MethodCall, result: MethodChannel.Result) {
        if (uninstallRequest != null) throw HostError("busy", getString(R.string.ui_uninstall_already_requested))
        val component = call.argument<String>("component") ?: throw IllegalArgumentException("Missing component")
        val user = serial(call)
        uninstallRequest = result
        worker.execute {
            try {
                val prompt = requireNotNull(apps).uninstallIntent(component, user)
                main.post {
                    if (uninstallRequest !== result) return@post
                    try { startActivityForResult(prompt, UNINSTALL_REQUEST) } catch (failure: RuntimeException) { rejectUninstall(failure) }
                }
            } catch (failure: RuntimeException) {
                main.post { if (uninstallRequest === result) rejectUninstall(failure) }
            }
        }
    }

    private fun rejectUninstall(failure: RuntimeException) {
        val result = uninstallRequest ?: return
        uninstallRequest = null
        val code = when (failure) {
            is HostError -> failure.code
            is SecurityException -> "permission_missing"
            else -> "unavailable"
        }
        result.error(code, failure.message, null)
    }

    private fun background(result: MethodChannel.Result, task: Callable<*>) = background(worker, result, task)
    private fun background(executor: Executor, result: MethodChannel.Result, task: Callable<*>) {
        executor.execute {
            try {
                val value = task.call()
                main.post { if (attached || result is SystemEffects.Receipt) result.success(value) }
            } catch (error: Exception) { backgroundError(result, error) }
        }
    }

    private fun backgroundError(result: MethodChannel.Result, error: Exception) {
        val code = when (error) {
            is HostError -> error.code
            is android.database.sqlite.SQLiteFullException -> "storage_full"
            is android.database.sqlite.SQLiteDatabaseLockedException -> "storage_busy"
            else -> "host_failure"
        }
        main.post { if (attached || result is SystemEffects.Receipt) result.error(code, error.message, null) }
    }

    private fun readConfiguration(call: MethodCall, result: MethodChannel.Result) {
        worker.execute {
            try {
                val config = requireNotNull(storage).configuration(call)
                if (config.photo() == null) {
                    main.post { if (attached) result.success(config.reply()) }
                    return@execute
                }
                photoWorker.execute {
                    val reply = config.render(requireNotNull(storage).wallpaper.renderer)
                    main.post { if (attached) result.success(reply) }
                }
            } catch (error: RuntimeException) { backgroundError(result, error) }
        }
    }

    private fun syncWallpaper() {
        val request = ++wallpaperRequestGeneration
        // The built-in Folio desktop composites its transparent paper window
        // with the system surface even if a previous theme saved a photo mode.
        if (boot?.project() == ProfileStore.BUILTIN && !BuildConfig.ALLOW_OTHER_WALLPAPERS) {
            window.addFlags(WindowManager.LayoutParams.FLAG_SHOW_WALLPAPER)
            return
        }
        val source = profile ?: return
        worker.execute {
            val mode = try {
                store?.let { ProfileWallpaper(this, it, source).read().mode() }
            } catch (error: RuntimeException) {
                android.util.Log.w("LauncherWallpaper", "Unable to read desktop wallpaper mode", error)
                return@execute
            }
            main.post {
                if (!attached || request != wallpaperRequestGeneration) return@post
                automation?.update(mode != "photo" && mode != "gradient")
                if (mode == "photo" || mode == "gradient") window.clearFlags(WindowManager.LayoutParams.FLAG_SHOW_WALLPAPER)
                else window.addFlags(WindowManager.LayoutParams.FLAG_SHOW_WALLPAPER)
            }
        }
    }

    override fun onStart() {
        super.onStart()
        metrics.start(window)
        visible = true
        runtimeLifecycle.update(visible, resumed, firstFrame)
    }

    override fun onStop() {
        metrics.stop(window)
        visible = false
        runtimeLifecycle.update(visible, resumed, firstFrame)
        super.onStop()
    }

    override fun onResume() {
        super.onResume()
        screenEvents?.emit("desktopResume")
        LauncherLinkService.keepConnected(this)
        val store = this.store ?: return
        if (boot != null && !resumeDesktopVersion()) return
        if (resumedBefore) metrics.returning()
        resumedBefore = true
        resumed = true
        runtimeLifecycle.update(visible, resumed, firstFrame)
        playback.resume(true)
        sensors?.setResumed(true)
        apps?.setResumed(true)
        calendarChanges?.setResumed(true)
        widgets?.resumed(true)
        if (!firstFrame && boot?.project() != ProfileStore.BUILTIN) main.postDelayed(recoverMissingFrame, 20000)
        syncWallpaper()
        methods?.invokeMethod("config.changed", null)
        PinRequestActivity.take()?.let { pin ->
            if (pin.requestType == android.content.pm.LauncherApps.PinItemRequest.REQUEST_TYPE_APPWIDGET) widgets?.confirmPin(pin)
            else {
                shortcutPin?.receive(pin)
                gateway?.handle(MethodCall("shortcuts.handlePin", emptyMap<String, Any>()), object : MethodChannel.Result {
                    override fun success(result: Any?) {}
                    override fun notImplemented() {}
                    override fun error(code: String, message: String?, details: Any?) {
                        if (code != "cancelled") Toast.makeText(this@HomeActivity, message, Toast.LENGTH_LONG).show()
                    }
                })
            }
        }
        worker.execute {
            try { pinnedShortcuts?.recover(); pinnedShortcuts?.drain() }
            catch (error: RuntimeException) { android.util.Log.w("LauncherShortcuts", "Deferred pin cleanup") }
        }
    }

    private fun resumeDesktopVersion(): Boolean {
        val next = store?.let { DesktopDeployment.get(it.readableDatabase, "pending") }
        val current = boot ?: return true
        val adopting = next != null && current.sameCode(next)
        if (adopting) {
            val selected = DesktopDeployment.begin(requireNotNull(store), false)
            if (!current.sameCode(selected)) {
                startActivity(Intent(this, RecoveryActivity::class.java).putExtra("builtin", true))
                return false
            }
            processVersion = selected
        }
        if (current != processVersion) {
            recreate()
            return false
        }
        if (adopting) confirmDisplayedVersion()
        return true
    }

    override fun onWindowFocusChanged(focused: Boolean) {
        super.onWindowFocusChanged(focused)
        if (!focused) haptics?.release()
        screenEvents?.emit(if (focused) "desktopFocus" else "desktopBlur")
    }

    override fun onPause() {
        screenEvents?.emit("desktopPause")
        haptics?.release()
        metrics.paused()
        resumed = false
        folioHealth?.stop()
        runtimeLifecycle.update(visible, resumed, firstFrame)
        main.removeCallbacks(recoverMissingFrame)
        playback.resume(false)
        sensors?.setResumed(false)
        apps?.setResumed(false)
        calendarChanges?.setResumed(false)
        widgets?.resumed(false)
        super.onPause()
    }

    override fun onActivityResult(request: Int, code: Int, data: Intent?) {
        super.onActivityResult(request, code, data)
        if (AgentImagePicker.result(this, request, code, data)) return
        if (assetCalls?.activityResult(request, code, data) == true) return
        homeRole.result(this, request)
        if (request == UNINSTALL_REQUEST) {
            val pending = uninstallRequest ?: return
            uninstallRequest = null
            val failure = uninstallFailure(this, code, data)
            if (failure == null) pending.success(null) else pending.error(failure.code, failure.message, null)
            apps?.directoryChanged()
            return
        }
        if (request == WALLPAPER_REQUEST && wallpaperRequest != null) {
            val pending = wallpaperRequest!!
            wallpaperRequest = null
            if (code == RESULT_OK && data?.extras != null) pending.success(WallpaperActivity.resultValues(requireNotNull(data.extras)))
            else if (data?.hasExtra("error") == true) pending.error(data.getStringExtra("error") ?: "host_failure", data.getStringExtra("message"), null)
            else pending.error("cancelled", getString(R.string.ui_wallpaper_operation_cancelled), null)
        }
        gateway?.activityResult(request, code, data)
        widgets?.result(request, code)
    }

    override fun onRequestPermissionsResult(request: Int, names: Array<String>, grants: IntArray) {
        super.onRequestPermissionsResult(request, names, grants)
        folioHealth?.permissionResult(request)
        gateway?.permissionResult(request, names, grants)
    }

    override fun cleanUpFlutterEngine(engine: FlutterEngine) {
        automation?.close()
        automation = null
        folioHealth?.close()
        folioHealth = null
        screenEvents?.close()
        screenEvents = null
        layerBridge?.close()
        layerBridge = null
        if (wallpaperRenderer?.get() === this) wallpaperRenderer = null
        haptics?.release()
        frameTimings?.setMethodCallHandler(null)
        metrics.stop(window)
        linkedPlugins?.close(engine)
        databases?.let { databaseWorker.execute(it::close) }
        databaseWorker.shutdown()
        assetCalls?.close()
        assetWorker.shutdown()
        homeRole.close()
        runtimeLifecycle.close()
        streams?.close()
        shortcutPin?.close()
        SystemEffects.windowClosed(uninstallRequest)
        uninstallRequest = null
        widgets?.close()
        storageEvents?.close()
        SystemEffects.windowClosed(wallpaperRequest)
        wallpaperRequest = null
        gateway?.close()
        attached = false
        methods?.setMethodCallHandler(null)
        engine.removeEngineLifecycleListener(engineLifecycle)
        sensors?.clear()
        worker.execute {
            photoWorker.shutdownNow()
            try { store?.let { WidgetPlacements.drain(this, it.writableDatabase) } }
            finally { store?.close(); store = null }
        }
        iconWorker.shutdownNow()
        worker.shutdown()
        super.cleanUpFlutterEngine(engine)
    }

}
