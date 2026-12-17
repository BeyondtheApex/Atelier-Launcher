package dev.flutterlauncher.home

import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.media.AudioAttributes
import android.net.Uri
import android.os.*
import java.util.UUID

/** One vibrator owner across the host processes. */
class HapticProvider : ContentProvider() {
    private class Playback(val token: IBinder, val id: String, val death: IBinder.DeathRecipient)
    private var playing: Playback? = null
    private val vibrator get() = requireNotNull(context?.getSystemService(Vibrator::class.java))

    @Suppress("DEPRECATION")
    @Synchronized override fun call(method: String, arg: String?, extras: Bundle?): Bundle {
        val token = requireNotNull(extras?.getBinder("owner")) { "Missing haptic owner" }
        val current = playing
        if (method == "release") {
            val matches = current != null && current.token == token && current.id == arg
            if (matches) stop(requireNotNull(current))
            return Bundle().apply { putBoolean("released", matches) }
        }
        require(method == "play") { "Unknown haptic operation" }
        val effect = requireNotNull(extras.getParcelable<VibrationEffect>("effect")) { "Missing vibration effect" }
        val id = UUID.randomUUID().toString()
        val death = IBinder.DeathRecipient { synchronized(this) { playing?.takeIf { it.id == id }?.let(::stop) } }
        try { token.linkToDeath(death, 0) }
        catch (dead: RemoteException) { throw IllegalStateException("Haptic owner exited", dead) }
        try {
            current?.let(::stop)
            if (Build.VERSION.SDK_INT >= 33) vibrator.vibrate(effect, VibrationAttributes.createForUsage(VibrationAttributes.USAGE_TOUCH))
            else vibrator.vibrate(effect, AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_ASSISTANCE_SONIFICATION)
                .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION).build())
        } catch (failure: RuntimeException) {
            token.unlinkToDeath(death, 0)
            throw failure
        }
        playing = Playback(token, id, death)
        return Bundle().apply { putString("handle", id) }
    }

    private fun stop(current: Playback) {
        try { vibrator.cancel() }
        finally { playing = null; current.token.unlinkToDeath(current.death, 0) }
    }

    override fun onCreate() = true
    override fun getType(uri: Uri): String? = null
    override fun query(uri: Uri, projection: Array<out String>?, selection: String?, args: Array<out String>?, sort: String?): Cursor = throw UnsupportedOperationException()
    override fun insert(uri: Uri, values: ContentValues?): Uri = throw UnsupportedOperationException()
    override fun update(uri: Uri, values: ContentValues?, selection: String?, args: Array<out String>?): Int = throw UnsupportedOperationException()
    override fun delete(uri: Uri, selection: String?, args: Array<out String>?): Int = throw UnsupportedOperationException()
    companion object { internal val URI: Uri = Uri.parse("content://dev.flutterlauncher.home.haptics") }
}
