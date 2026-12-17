package dev.flutterlauncher.runner.checks

import android.app.Activity
import android.app.Instrumentation
import android.content.pm.PackageManager
import android.hardware.display.DisplayManager
import android.content.pm.ApplicationInfo
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.media.ImageReader
import android.os.Handler
import android.os.Looper
import dev.flutterlauncher.contract.PreviewServiceRpc
import dev.flutterlauncher.runner.RunnerVmSession
import android.os.Build
import android.os.Bundle
import android.os.Process
import android.os.SystemClock
import io.flutter.embedding.engine.FlutterJNI
import io.flutter.view.VsyncWaiter
import java.io.File
import java.util.UUID

/** Exercise the installed JNI library inside the actual runner UID, using a real runner-compiled Kernel. */
class VmTransportProbe : Instrumentation() {
    private lateinit var arguments: Bundle

    override fun onCreate(arguments: Bundle) {
        super.onCreate(arguments)
        this.arguments = arguments
        start()
    }

    override fun onStart() {
        val report = Bundle()
        var frameInputs: File? = null
        try {
            val app = targetContext
            val info = app.packageManager.getPackageInfo(app.packageName, PackageManager.GET_PERMISSIONS)
            val host = app.packageManager.getPackageInfo(dev.flutterlauncher.contract.RunnerPeer.HOME, PackageManager.GET_PERMISSIONS)
            check(host.requestedPermissions.orEmpty().toSet().containsAll(info.requestedPermissions.orEmpty().toList()))
            check(Process.myUid() == app.applicationInfo.uid && Process.myUid() != host.applicationInfo!!.uid)
            report.putInt("uid", Process.myUid())
            report.putBoolean("permissionsWithinHost", true)

            if (arguments.getString("checkJitStartup") == "true") {
                checkJitStartup(app, report)
                finish(Activity.RESULT_OK, report)
                return
            }

            if (arguments.getString("checkSourceHandle") == "true") {
                sendStatus(1, Bundle().apply { putString("state", "waiting-for-source-archive") })
                checkSourceHandle(requireNotNull(arguments.getString("project")), android.os.Process.myUid(), report)
                finish(Activity.RESULT_OK, report)
                return
            }

            if (arguments.getString("checkJitFrames") == "true") {
                frameInputs = app.cacheDir.resolve("vm-reload/" + UUID.randomUUID())
                checkJitStartup(app, report, frameInputs)
            }
            val kernel = (frameInputs?.resolve("initial.dill") ?: File(requireNotNull(arguments.getString("kernel")))).canonicalFile
            val raster = frameInputs != null || arguments.getString("reload") == "true"
            val parent = app.cacheDir.resolve(if (raster) "vm-reload" else "jit-kernels").canonicalFile
            check(kernel.toPath().startsWith(parent.toPath()))
            check(kernel.isFile && kernel.extension == "dill")
            val assets = if (raster) {
                check(kernel.name == "initial.dill" && kernel.parentFile?.parentFile == parent)
                val archive = kernel.resolveSibling("assets.apk")
                check(archive.isFile && archive.setReadOnly())
                val info = ApplicationInfo(app.applicationInfo)
                val paths = (info.splitSourceDirs ?: emptyArray()) + archive.path
                info.splitSourceDirs = paths
                info.splitPublicSourceDirs = paths.clone()
                app.packageManager.getResourcesForApplication(info).assets
            } else app.assets
            val socket = app.cacheDir.resolve("vm-" + UUID.randomUUID().toString().take(8)).absolutePath
            // Exercise a newly compiled ABI before its companion ABI has finished building.
            val library = if (arguments.getString("staged") == "true")
                app.codeCacheDir.resolve("probe-libflutter_preview.so").absolutePath
            else app.applicationInfo.nativeLibraryDir + "/libflutter_preview.so"
            val stock = arguments.getString("stock") == "true"
            val jni = FlutterJNI()
            var reader: ImageReader? = null
            var executor: io.flutter.embedding.engine.dart.DartExecutor? = null
            runOnMainSync {
                System.load(library)
                VsyncWaiter.getInstance(app.getSystemService(DisplayManager::class.java), jni).init()
                val host = if (stock) "127.0.0.1" else "unix:$socket"
                jni.init(app, arrayOf("--icu-symbol-prefix=_binary_icudtl_dat", "--icu-native-lib-path=$library",
                    "--vm-service-host=$host", "--vm-service-port=0"),
                    kernel.path, app.filesDir.path, app.cacheDir.path, 0, Build.VERSION.SDK_INT)
                jni.attachToNative()
                if (raster) {
                    executor = io.flutter.embedding.engine.dart.DartExecutor(jni, assets).also { it.onAttachedToJNI() }
                    val side = 384
                    reader = ImageReader.newInstance(side, side, PixelFormat.RGBA_8888, 3).also {
                        it.setOnImageAvailableListener({ source -> source.acquireLatestImage()?.close() }, Handler(Looper.getMainLooper()))
                        jni.onSurfaceCreated(it.surface)
                    }
                    jni.onSurfaceChanged(side, side)
                    val none = IntArray(0)
                    jni.setViewportMetrics(1f, side, side, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 8,
                        none, none, none, side, side, side, side, 0, 0, 0, 0)
                }
                jni.runBundleAndSnapshotFromLibrary("flutter_assets", "main", null, assets, null, 1L)
                executor?.let { io.flutter.embedding.engine.systemchannels.LifecycleChannel(it).appIsResumed() }
            }
            val deadline = SystemClock.elapsedRealtime() + if (stock) 5000 else 30000
            while (FlutterJNI.getVMServiceUri().isNullOrEmpty() && SystemClock.elapsedRealtime() < deadline) {
                SystemClock.sleep(100)
            }
            val uri = FlutterJNI.getVMServiceUri()
            if (stock) {
                check(uri.isNullOrEmpty()) { "Unexpected listener for stock runner" }
                report.putString("service", "stock TCP listener unavailable")
            } else {
                val vm = PreviewServiceRpc.request(requireNotNull(uri) { "VM did not publish its address" },
                    File(socket), "getVM", null, null)
                check(vm.getString("type") == "VM")
                report.putString("isolate", vm.getJSONArray("isolates").getJSONObject(0).getString("id"))
                if (raster) {
                    val isolate = requireNotNull(report.getString("isolate"))
                    saveFrame(jni, kernel.resolveSibling("before.png"), 0xff234bc7.toInt())
                    val result = PreviewServiceRpc.request(uri, File(socket), "reloadSources", isolate, kernel.resolveSibling("delta.dill"))
                    check(result.getBoolean("success")) { result.toString() }
                    PreviewServiceRpc.request(uri, File(socket), "ext.flutter.reassemble", isolate, null)
                    saveFrame(jni, kernel.resolveSibling("after.png"), 0xff16aa49.toInt())
                    report.putBoolean("reloadedFrame", true)
                }
                arguments.getString("session")?.let { raw ->
                    val id = UUID.fromString(raw).toString()
                    val end = app.cacheDir.resolve("end-" + id)
                    try {
                        RunnerVmSession(kernel.parentFile!!.name, id, File(socket), uri).use {
                            val status = Bundle().apply { putString("session", id) }
                            sendStatus(1, status)
                            val until = SystemClock.elapsedRealtime() + 240000
                            while (!end.exists() && SystemClock.elapsedRealtime() < until) SystemClock.sleep(100)
                            check(end.exists()) { "Timed out waiting for DevTools" }
                        }
                        val after = PreviewServiceRpc.request(uri, File(socket), "getVM", null, null)
                        check(after.getJSONArray("isolates").getJSONObject(0).getString("id") == report.getString("isolate"))
                        report.putBoolean("internalVmAvailable", true)
                    } finally { end.delete() }
                }
            }
            runOnMainSync {
                reader?.let { jni.onSurfaceDestroyed(); it.close() }
                executor?.onDetachedFromJNI()
                jni.detachFromNativeAndReleaseResources()
            }
            finish(Activity.RESULT_OK, report)
        } catch (error: Throwable) {
            report.putString("failure", error.stackTraceToString())
            finish(Activity.RESULT_CANCELED, report)
        } finally {
            frameInputs?.deleteRecursively()
        }
    }

    private fun saveFrame(jni: FlutterJNI, file: File, color: Int) {
        val until = SystemClock.elapsedRealtime() + 20000
        var observed = 0
        do {
            var frame: Bitmap? = null
            runOnMainSync { frame = jni.bitmap }
            frame?.let {
                try {
                    observed = it.getPixel(it.width / 2, it.height * 3 / 4)
                    if (observed == color) {
                        file.outputStream().use { out -> check(it.compress(Bitmap.CompressFormat.PNG, 100, out)) }
                        return
                    }
                } finally { it.recycle() }
            }
            SystemClock.sleep(100)
        } while (SystemClock.elapsedRealtime() < until)
        error("Expected frame pixel ${Integer.toHexString(color)}, received ${Integer.toHexString(observed)}")
    }
}
