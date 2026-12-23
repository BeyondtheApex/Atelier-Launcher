package dev.atelier.launcher

import android.app.KeyguardManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.SystemClock
import androidx.core.content.ContextCompat
import java.io.Closeable

/** Forward each source independently. No inferred transitions or replay. */
internal class ScreenEvents(
    private val context: Context,
    private val send: (Map<String, Any>) -> Unit
) : BroadcastReceiver(), Closeable {
    private val keyguard = context.getSystemService(KeyguardManager::class.java)
    val locked get() = keyguard?.isKeyguardLocked

    init {
        ContextCompat.registerReceiver(context, this, IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(Intent.ACTION_SCREEN_OFF)
            addAction(Intent.ACTION_USER_PRESENT)
        }, ContextCompat.RECEIVER_NOT_EXPORTED)
    }

    override fun onReceive(context: Context, intent: Intent) {
        intent.action?.let { emit(it) }
    }

    fun emit(action: String) {
        val event = mutableMapOf<String, Any>("action" to action, "elapsedNs" to SystemClock.elapsedRealtimeNanos())
        locked?.let { event["keyguardLocked"] = it }
        send(event)
    }

    override fun close() = context.unregisterReceiver(this)
}
