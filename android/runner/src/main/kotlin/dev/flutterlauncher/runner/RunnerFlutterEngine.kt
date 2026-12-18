package dev.flutterlauncher.runner

import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.res.AssetManager
import io.flutter.FlutterInjector
import io.flutter.embedding.engine.FlutterJNI
import java.io.File

internal fun runnerAssets(context: Context, assets: File): AssetManager {
    val info = ApplicationInfo(context.applicationInfo)
    val paths = (info.splitSourceDirs ?: emptyArray()) + assets.path
    info.splitSourceDirs = paths
    info.splitPublicSourceDirs = paths.clone()
    return context.packageManager.getResourcesForApplication(info).assets
}

internal fun installRunnerEngine(context: Context, assets: File, artifact: File, socket: File, aot: Boolean,
                                onStart: (FlutterJNI) -> Unit = {}) {
    val bundle = runnerAssets(context, assets)
    check(aot || !socket.exists() || socket.delete()) { "Cannot retire old VM socket" }
    val library = File(context.applicationInfo.nativeLibraryDir, if (aot) "libflutter.so" else "libflutter_preview.so").path
    FlutterInjector.setInstance(FlutterInjector.Builder().setFlutterJNIFactory(object : FlutterJNI.Factory() {
        override fun provideFlutterJNI() = object : FlutterJNI() {
            override fun loadLibrary(context: Context) = System.load(library)
            override fun init(context: Context, args: Array<String>, unused: String?, storage: String,
                              caches: String, elapsed: Long, api: Int) {
                val flags = args.filterNot { it.startsWith("--aot-shared-library-name=") || it.startsWith("--icu-native-lib-path=") } +
                    if (aot) listOf("--icu-native-lib-path=$library", "--aot-shared-library-name=${artifact.path}")
                    else listOf("--icu-native-lib-path=$library", "--vm-service-host=unix:${socket.path}", "--vm-service-port=0")
                super.init(context, flags.toTypedArray(), if (aot) null else artifact.path, storage, caches, elapsed, api)
            }
            override fun runBundleAndSnapshotFromLibrary(path: String, entry: String?, source: String?,
                assets: AssetManager, arguments: List<String>?, engineId: Long) {
                onStart(this)
                super.runBundleAndSnapshotFromLibrary(path, entry, source, bundle, arguments, engineId)
            }
        }
    }).build())
}
