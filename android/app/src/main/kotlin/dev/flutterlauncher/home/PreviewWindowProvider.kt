package dev.flutterlauncher.home

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.database.MatrixCursor
import android.graphics.Bitmap
import android.os.Binder
import android.os.Bundle
import dev.flutterlauncher.contract.RunnerPeer
import java.io.ByteArrayOutputStream
import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.net.Uri

/** A stable provider reference lets Android account for the visible runner's dependency on this process. */
open class PreviewWindowProvider : ContentProvider() {
    override fun onCreate() = true
    override fun getType(uri: Uri): String? = null
    override fun query(uri: Uri, projection: Array<out String>?, selection: String?,
                       selectionArgs: Array<out String>?, sortOrder: String?): Cursor {
        val app = requireNotNull(context)
        require(Binder.getCallingUid() == RunnerPeer.uid(app, RunnerPeer.RUNNER))
        val aot = this is AotWindowProvider || this is SecondAotWindowProvider
        val second = this is SecondAotWindowProvider || this is SecondPreviewWindowProvider
        val (project, session) = if (aot) {
            val root = checkNotNull(AotPreviewActivity.current)
            root.project to root.session
        } else {
            val root = checkNotNull(JitPreparationActivity.session)
            root.project.id() to root.sessionId
        }
        require(uri == RunnerPeer.previewWindowUri(second, session, aot))
        val rootOwner = if (aot) checkNotNull(AotPreviewActivity.current) else checkNotNull(JitPreparationActivity.session?.queries?.owner)
        val registration = PreviewLayers.info(rootOwner, session)
        val cursor = MatrixCursor(arrayOf("icon"))
        ProfileStore(app).use { store ->
            if (StudioSettings.enabled(store, project, true)) {
                val target = if (aot) {
                    if (second) SecondAotToolsActivity::class.java else AotToolsActivity::class.java
                } else if (second) SecondRunnerToolsActivity::class.java else RunnerToolsActivity::class.java
                val open = Intent(app, target).setAction(PreviewToolsHost.ACTION_AGENT).setData(uri)
                    .putExtra("project", project).putExtra("session", session)
                val action = PendingIntent.getActivity(app, 1, open, PendingIntent.FLAG_IMMUTABLE)
                cursor.extras = Bundle().apply { putParcelable("agent", action) }
                val icon = StudioSettings.art(store, StudioSettings.AGENT)?.bitmap()
                cursor.addRow(arrayOf<Any?>(icon?.let { ByteArrayOutputStream().use { out ->
                    it.compress(Bitmap.CompressFormat.PNG, 100, out)
                    out.toByteArray()
                } }))
            }
        }
        cursor.extras = (cursor.extras ?: Bundle()).let { extra ->
            Bundle(extra).apply { putParcelable("register", android.os.Messenger(android.os.Handler(android.os.Looper.getMainLooper()) { msg ->
                if (msg.sendingUid == RunnerPeer.uid(app, RunnerPeer.RUNNER) && !rootOwner.isDestroyed) {
                    registration.putBinder("renderer", msg.replyTo.binder)
                    PreviewLayers.command(app, "ready", registration)
                }
                true
            })) }
        }
        return cursor
    }

    companion object {
        fun notifyDock(context: Context) {
            val aot = AotPreviewActivity.current
            val jit = JitPreparationActivity.session
            val uri = when {
                aot != null -> RunnerPeer.previewWindowUri(aot is SecondAotPreviewActivity, aot.session, true)
                jit != null -> RunnerPeer.previewWindowUri(jit.queries?.owner is SecondJitPreparationActivity, jit.sessionId)
                else -> return
            }
            context.contentResolver.notifyChange(uri, null)
        }
    }
    override fun insert(uri: Uri, values: ContentValues?): Uri = throw UnsupportedOperationException()
    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int =
        throw UnsupportedOperationException()
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = throw UnsupportedOperationException()
}

class SecondPreviewWindowProvider : PreviewWindowProvider()

class AotWindowProvider : PreviewWindowProvider()
class SecondAotWindowProvider : PreviewWindowProvider()
