package dev.atelier.launcher

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Process
import androidx.core.content.ContextCompat
import io.flutter.plugin.common.EventChannel

internal class StorageEvents(private val context: Context, private val profile: String,
                            private val appNamesChanged: Runnable, private val pinsChanged: Runnable,
                            private val externalConfigChanged: Runnable) : BroadcastReceiver() {
    @JvmField val storage = Subscription()
    @JvmField val wallpaper = Subscription()
    @JvmField val config = Subscription()

    init {
        ContextCompat.registerReceiver(context, this, IntentFilter(ACTION), PERMISSION, null, ContextCompat.RECEIVER_NOT_EXPORTED)
    }

    override fun onReceive(context: Context, intent: Intent) {
        if (profile != intent.getStringExtra("profile")) return
        val instance = intent.getStringExtra("instance")
        if (instance == null || instance == PinnedShortcuts.SCOPE) pinsChanged.run()
        if (instance == null || instance == CommonProfiles.LIBRARY || AppNames.owns(instance) || IconSets.owns(instance)) appNamesChanged.run()
        storage.changed(instance)
        config.changed(instance)
        val changed = intent.getBooleanExtra("wallpaper", false)
        if (changed) wallpaper.changed(null)
        if (instance == CommonProfiles.THEME || (instance.isNullOrEmpty() || instance == CommonProfiles.PAPER || instance == CommonProfiles.LIBRARY) && (changed || intent.getIntExtra("pid", -1) != Process.myPid())) externalConfigChanged.run()
    }

    fun close() = context.unregisterReceiver(this)

    class Subscription : EventChannel.StreamHandler {
        private var sink: EventChannel.EventSink? = null
        override fun onListen(args: Any?, events: EventChannel.EventSink) { sink = events; changed(null) }
        fun changed(instance: String?) { sink?.success(instance) }
        override fun onCancel(args: Any?) { sink = null }
    }

    companion object {
        private const val ACTION = "dev.atelier.launcher.STORAGE_CHANGED"
        private const val PERMISSION = "dev.atelier.launcher.permission.STORAGE_EVENTS"
        @JvmStatic fun publish(context: Context, profile: String, instance: String?, wallpaper: Boolean) {
            context.sendBroadcast(Intent(ACTION).setPackage(context.packageName)
                .putExtra("profile", profile).putExtra("instance", instance).putExtra("wallpaper", wallpaper)
                .putExtra("pid", Process.myPid()).addFlags(Intent.FLAG_RECEIVER_REGISTERED_ONLY), PERMISSION)
        }
    }
}
