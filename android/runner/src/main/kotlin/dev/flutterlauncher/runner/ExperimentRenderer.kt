package dev.flutterlauncher.runner

import android.app.Presentation
import android.app.Service
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.Image
import android.media.ImageReader
import android.os.*
import dev.flutterlauncher.contract.IExperimentRenderer
import dev.flutterlauncher.contract.PreviewServiceRpc
import io.flutter.embedding.engine.FlutterEngine
import io.flutter.embedding.engine.FlutterJNI
import io.flutter.embedding.engine.dart.DartExecutor
import io.flutter.embedding.android.FlutterView
import android.view.WindowManager
import io.flutter.embedding.engine.renderer.FlutterUiDisplayListener
import java.io.File
import java.util.UUID
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit

/** Headless Flutter surface in a process reserved for Agent experiments. */
open class ExperimentRenderer : Service() {
    private val main = Handler(Looper.getMainLooper())
    private var engine: FlutterEngine? = null
    private lateinit var frames: dev.flutterlauncher.contract.AutomationEndpoint
    private lateinit var work: File
    private lateinit var socket: File
    private var reader: ImageReader? = null
    private var display: VirtualDisplay? = null
    private var window: Presentation? = null
    private var frame: Image? = null
    @Volatile private var displayed = false

    private fun <T> ui(block: () -> T): T {
        val task = FutureTask(block)
        main.post(task)
        return task.get(15, TimeUnit.SECONDS)
    }

    private val endpoint = object : IExperimentRenderer.Stub() {
        override fun launch(run: String, arguments: Array<out String>, stdout: ParcelFileDescriptor,
                            stderr: ParcelFileDescriptor): Int {
            stdout.use { android.system.Os.dup2(it.fileDescriptor, 1) }
            stderr.use { android.system.Os.dup2(it.fileDescriptor, 2) }
            require(UUID.fromString(run).toString() == run)
            return ui {
                check(engine == null)
                work = cacheDir.resolve("dart-runs/$run")
                android.system.Os.setenv("TMPDIR", work.resolve("tmp").path, true)
                android.system.Os.setenv("HOME", work.resolve("project").path, true)
                socket = cacheDir.resolve("experiment-$run.sock")
                installRunnerEngine(this@ExperimentRenderer, work.resolve("assets.apk"), work.resolve("initial.dill"), socket, false)
                val runtime = FlutterEngine(applicationContext, emptyArray(), false)
                engine = runtime
                frames = dev.flutterlauncher.contract.AutomationEndpoint(runtime.dartExecutor.binaryMessenger, android.os.Process.myUid()) { }
                registerRunnerPlugins(runtime)
                val surface = ImageReader.newInstance(720, 960, PixelFormat.RGBA_8888, 3)
                reader = surface
                surface.setOnImageAvailableListener({ queue ->
                    frame?.close()
                    frame = queue.acquireLatestImage()
                }, main)
                val manager = getSystemService(DisplayManager::class.java)
                val virtual = checkNotNull(manager.createVirtualDisplay("Dart experiment", 720, 960, 320,
                    surface.surface, DisplayManager.VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY or
                        DisplayManager.VIRTUAL_DISPLAY_FLAG_PRESENTATION))
                display = virtual
                val presentation = Presentation(this@ExperimentRenderer, virtual.display)
                window = presentation
                val view = FlutterView(presentation.context)
                presentation.setContentView(view)
                presentation.window?.addFlags(WindowManager.LayoutParams.FLAG_FULLSCREEN)
                presentation.show()
                view.attachToFlutterEngine(runtime)
                runtime.renderer.addIsDisplayingFlutterUiListener(object : FlutterUiDisplayListener {
                    override fun onFlutterUiDisplayed() { displayed = true }
                    override fun onFlutterUiNoLongerDisplayed() { displayed = false }
                })
                runtime.navigationChannel.setInitialRoute("/")
                runtime.dartExecutor.executeDartEntrypoint(DartExecutor.DartEntrypoint.createDefault(), arguments.toList())
                runtime.lifecycleChannel.aWindowIsFocused()
                runtime.lifecycleChannel.appIsResumed()
                Process.myPid()
            }
        }
        override fun ready() = displayed
        override fun pssKb() = Debug.getPss()
        override fun frame(request: String): ParcelFileDescriptor {
            check(displayed)
            val pipe = ParcelFileDescriptor.createReliablePipe()
            frames.frame(request, pipe[1])
            return pipe[0]
        }
        override fun capture(): ParcelFileDescriptor {
            check(displayed) { "surface_unavailable" }
            val bitmap = ui {
                val image = checkNotNull(frame) { "surface_unavailable" }
                val plane = image.planes.single()
                val padded = Bitmap.createBitmap(plane.rowStride / plane.pixelStride, image.height, Bitmap.Config.ARGB_8888)
                padded.copyPixelsFromBuffer(plane.buffer.apply { rewind() })
                if (padded.width == image.width) padded else Bitmap.createBitmap(padded, 0, 0, image.width, image.height)
                    .also { padded.recycle() }
            }
            val target = File.createTempFile("frame-", ".png", work)
            try {
                target.outputStream().use { check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) }
                return ParcelFileDescriptor.open(target, ParcelFileDescriptor.MODE_READ_ONLY)
            } finally { bitmap.recycle(); target.delete() }
        }
        override fun applyDelta(): String {
            val uri = checkNotNull(FlutterJNI.getVMServiceUri()) { "debug_unavailable" }
            val isolate = PreviewServiceRpc.request(uri, socket, "getVM", null, null)
                .getJSONArray("isolates").getJSONObject(0).getString("id")
            val result = PreviewServiceRpc.request(uri, socket, "reloadSources", isolate, work.resolve("delta.dill"))
            if (result.optBoolean("success")) PreviewServiceRpc.request(uri, socket, "ext.flutter.reassemble", isolate, null)
            return result.toString()
        }
        override fun shutdown() { Process.killProcess(Process.myPid()) }
    }

    override fun onBind(intent: Intent) = endpoint
    override fun onDestroy() {
        super.onDestroy()
        Process.killProcess(Process.myPid())
    }
}
