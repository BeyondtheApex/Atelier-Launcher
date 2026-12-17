package dev.flutterlauncher.home

import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.content.res.AssetManager
import java.io.IOException
import java.nio.file.Path

internal object ProjectAssets {
    const val FILENAME = "assets.apk"

    @JvmStatic @Throws(IOException::class)
    fun open(context: Context, archive: Path): AssetManager {
        val info = ApplicationInfo(context.applicationInfo)
        val paths = (info.splitSourceDirs ?: emptyArray()) + archive.toRealPath().toString()
        info.splitSourceDirs = paths
        info.splitPublicSourceDirs = paths.clone()
        return try { context.packageManager.getResourcesForApplication(info).assets }
        catch (missing: PackageManager.NameNotFoundException) { throw IOException("无法挂载资源包", missing) }
    }
}
