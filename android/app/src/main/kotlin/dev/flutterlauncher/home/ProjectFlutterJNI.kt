package dev.flutterlauncher.home

import android.content.res.AssetManager
import io.flutter.embedding.engine.FlutterJNI

/** Each engine resolves rootBundle, fonts and images through its selected project's resources. */
internal open class ProjectFlutterJNI(private val resources: AssetManager) : FlutterJNI() {
    override fun runBundleAndSnapshotFromLibrary(bundlePath: String, entrypointFunctionName: String?,
        pathToEntrypointFunction: String?, assetManager: AssetManager, entrypointArgs: List<String>?, engineId: Long) {
        super.runBundleAndSnapshotFromLibrary(bundlePath, entrypointFunctionName, pathToEntrypointFunction,
            resources, entrypointArgs, engineId)
    }
}
