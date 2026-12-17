package dev.flutterlauncher.home

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.graphics.Bitmap
import android.net.Uri
import android.os.Bundle
import android.os.ParcelFileDescriptor
import dev.flutterlauncher.contract.IRunner
import dev.flutterlauncher.contract.IRunnerPreviewVm
import dev.flutterlauncher.contract.RunnerPeer
import dev.flutterlauncher.contract.writeFlutterFrame

internal object WallpaperFrame {
    private const val EDGE = 1440
    const val METHOD = "capture"
    const val ORIGIN = "wallpaperRenderer"

    fun authority(context: Context) = "${context.packageName}.wallpaper-frame"

    fun origin(slot: String?, session: String) = Bundle().apply {
        putString("slot", slot)
        putString("session", session)
    }

    suspend fun capture(context: Context, project: String, profile: String, origin: Bundle?): Bitmap {
        if (origin == null) {
            return RunnerFrame.read(context, EDGE) { peer ->
                val uri = Uri.Builder().scheme("content").authority(authority(context)).build()
                val args = Bundle().apply {
                    putParcelable("output", peer)
                    putInt("edge", EDGE)
                }
                check(context.contentResolver.call(uri, METHOD, project, args) != null)
            }.bitmap
        }
        val slot = requireNotNull(origin.getString("slot"))
        val session = requireNotNull(origin.getString("session"))
        check(ProfileStore(context).use { PreviewProfiles.owns(it, profile, project, slot) })
        val service = when (slot) {
            "jit" -> ".RunnerVmService"
            "jit2" -> ".SecondRunnerVmService"
            "aot" -> ".RunnerAotFrameService"
            "aot2" -> ".SecondRunnerAotFrameService"
            else -> error("Invalid preview slot")
        }
        return withRunnerService(context, RunnerPeer.RUNNER + service) { binder, _ ->
            val remote = IRunnerPreviewVm.Stub.asInterface(binder)
            RunnerFrame.read(context, EDGE) { peer -> remote.capture(IRunner.PROTOCOL_VERSION, project, session, EDGE, peer) }.bitmap
        }
    }
}

/** Private endpoint in the same process as the formal desktop renderer. */
class WallpaperFrameProvider : ContentProvider() {
    override fun onCreate() = true

    @Suppress("DEPRECATION")
    override fun call(method: String, arg: String?, extras: Bundle?): Bundle? {
        if (method != WallpaperFrame.METHOD || arg == null || extras == null) return null
        val output = extras.getParcelable<ParcelFileDescriptor>("output") ?: return null
        val edge = extras.getInt("edge")
        kotlin.concurrent.thread(name = "desktop-wallpaper-frame") {
            runCatching {
                ParcelFileDescriptor.AutoCloseOutputStream(output).use { stream ->
                    writeFlutterFrame(stream, edge) { HomeActivity.wallpaperFrame(arg) }
                }
            }.onFailure { android.util.Log.w("WallpaperFrame", "Desktop frame unavailable", it) }
        }
        return Bundle()
    }

    override fun query(uri: Uri, projection: Array<out String>?, selection: String?, args: Array<out String>?, sort: String?): Cursor? = null
    override fun getType(uri: Uri): String? = null
    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun update(uri: Uri, values: ContentValues?, selection: String?, args: Array<out String>?) = 0
    override fun delete(uri: Uri, selection: String?, args: Array<out String>?) = 0
}
