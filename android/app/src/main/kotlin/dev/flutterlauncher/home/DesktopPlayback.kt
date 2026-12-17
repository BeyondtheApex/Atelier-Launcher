package dev.flutterlauncher.home

import android.app.Activity
import android.app.NotificationManager
import android.content.*
import android.graphics.Bitmap
import android.media.MediaMetadata
import android.util.Size
import java.io.ByteArrayOutputStream
import java.util.concurrent.Callable
import android.media.session.MediaController
import android.media.session.MediaSessionManager
import android.media.session.PlaybackState
import android.os.BatteryManager
import android.os.Build
import android.os.SystemClock
import android.provider.Settings
import android.service.notification.NotificationListenerService
import androidx.core.content.ContextCompat
import io.flutter.plugin.common.EventChannel

// Android grants MediaSessionManager access to an enabled listener. We only
// query controllers and never inspect, store or forward notification contents.
class PlaybackAccess : NotificationListenerService()

internal class BatteryEvents(private val context: Context) : BroadcastReceiver(), EventChannel.StreamHandler {
    private var sink: EventChannel.EventSink? = null
    override fun onReceive(context: Context, intent: Intent) {
        val level = intent.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
        val scale = intent.getIntExtra(BatteryManager.EXTRA_SCALE, 0)
        if (scale <= 0 || level < 0) return
        val state = when (intent.getIntExtra(BatteryManager.EXTRA_STATUS, 0)) {
            BatteryManager.BATTERY_STATUS_CHARGING -> "Charging"
            BatteryManager.BATTERY_STATUS_FULL -> "Full"
            BatteryManager.BATTERY_STATUS_DISCHARGING -> "Discharging"
            BatteryManager.BATTERY_STATUS_NOT_CHARGING -> "Not charging"
            else -> ""
        }
        sink?.success(mapOf("percent" to (100 * level / scale).coerceIn(0, 100), "state" to state))
    }
    override fun onListen(args: Any?, events: EventChannel.EventSink) {
        sink = events
        ContextCompat.registerReceiver(context, this, IntentFilter(Intent.ACTION_BATTERY_CHANGED), ContextCompat.RECEIVER_NOT_EXPORTED)
    }
    override fun onCancel(args: Any?) {
        if (sink != null) runCatching { context.unregisterReceiver(this) }
        sink = null
    }
}

internal class DesktopPlayback(private val activity: Activity) : EventChannel.StreamHandler {
    private val access = ComponentName(activity, PlaybackAccess::class.java)
    private val manager = activity.getSystemService(MediaSessionManager::class.java)
    private val notifications = activity.getSystemService(NotificationManager::class.java)
    private var sink: EventChannel.EventSink? = null
    private var resumed = false
    private var listening = false
    private var controllers = emptyList<MediaController>()
    private var active: MediaController? = null
    private var metadata: MediaMetadata? = null
    private var coverVersion = 0L
    private var trackVersion = 0L
    private val sessions = MediaSessionManager.OnActiveSessionsChangedListener { if (listening) bind(it.orEmpty()) }
    private val callback = object : MediaController.Callback() {
        override fun onMetadataChanged(metadata: MediaMetadata?) = publish(metadataChanged = true)
        override fun onPlaybackStateChanged(state: PlaybackState?) = publish()
        override fun onSessionDestroyed() { if (listening) refresh() }
    }

    private fun granted(): Boolean = if (Build.VERSION.SDK_INT >= 27)
        notifications.isNotificationListenerAccessGranted(access)
    else Settings.Secure.getString(activity.contentResolver, "enabled_notification_listeners")
        ?.split(':')?.any { ComponentName.unflattenFromString(it) == access } == true

    fun settings() {
        val intent = Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)
        if (Build.VERSION.SDK_INT >= 30) {
            val detail = Intent(Settings.ACTION_NOTIFICATION_LISTENER_DETAIL_SETTINGS)
                .putExtra(Settings.EXTRA_NOTIFICATION_LISTENER_COMPONENT_NAME, access.flattenToString())
            try { activity.startActivity(detail); return } catch (_: ActivityNotFoundException) {}
        }
        activity.startActivity(intent)
    }

    private fun detach() {
        if (listening) runCatching { manager.removeOnActiveSessionsChangedListener(sessions) }
        listening = false
        controllers.forEach { it.unregisterCallback(callback) }
        controllers = emptyList()
        active = null
        metadata = null
    }
    private fun bind(list: List<MediaController>) {
        controllers.forEach { it.unregisterCallback(callback) }
        controllers = list
        controllers.forEach { it.registerCallback(callback) }
        publish()
    }
    private fun refresh() {
        detach()
        if (!resumed || sink == null) return
        if (granted()) try {
            manager.addOnActiveSessionsChangedListener(sessions, access)
            listening = true
            bind(manager.getActiveSessions(access))
            return
        } catch (_: SecurityException) { detach() }
        sink?.success(mapOf("access" to false))
    }
    private fun publish(metadataChanged: Boolean = false) {
        if (!listening) return
        val player = controllers.firstOrNull { it.playbackState?.state == PlaybackState.STATE_PLAYING }
            ?: controllers.firstOrNull { it.playbackState?.state == PlaybackState.STATE_BUFFERING }
            ?: controllers.firstOrNull { it.playbackState?.state == PlaybackState.STATE_PAUSED }
            ?: controllers.firstOrNull { it.playbackState?.state in setOf(
                PlaybackState.STATE_CONNECTING, PlaybackState.STATE_FAST_FORWARDING, PlaybackState.STATE_REWINDING,
                PlaybackState.STATE_SKIPPING_TO_NEXT, PlaybackState.STATE_SKIPPING_TO_PREVIOUS,
                PlaybackState.STATE_SKIPPING_TO_QUEUE_ITEM) }
        val changedSession = active?.sessionToken != player?.sessionToken
        val meta = if (changedSession || metadataChanged) player?.metadata else metadata
        if (changedSession || metadata !== meta) {
            if (changedSession || metadata?.description?.mediaId != meta?.description?.mediaId ||
                metadata?.description?.title?.toString() != meta?.description?.title?.toString() ||
                metadata?.description?.subtitle?.toString() != meta?.description?.subtitle?.toString()) trackVersion++
            coverVersion++
            metadata = meta
        }
        active = player
        val state = player?.playbackState
        val playing = state?.state == PlaybackState.STATE_PLAYING
        val elapsed = if (playing && state != null && state.lastPositionUpdateTime > 0)
            ((SystemClock.elapsedRealtime() - state.lastPositionUpdateTime) * state.playbackSpeed.toDouble()).toLong() else 0L
        val title = meta?.getString(MediaMetadata.METADATA_KEY_TITLE)?.takeIf { it.isNotBlank() }
            ?: meta?.description?.title?.toString()
        sink?.success(mapOf("access" to true, "active" to (player != null),
            "sourcePackage" to player?.packageName, "trackVersion" to trackVersion,
            "coverVersion" to if (meta?.description?.iconBitmap != null || meta?.description?.iconUri?.scheme == "content") coverVersion else null,
            "title" to title?.take(512), "artist" to meta?.getString(MediaMetadata.METADATA_KEY_ARTIST)?.take(256),
            "playing" to playing, "duration" to meta?.getLong(MediaMetadata.METADATA_KEY_DURATION),
            "position" to (state?.position?.takeIf { it >= 0 }?.plus(elapsed)),
            "speed" to state?.playbackSpeed?.toDouble(),
            "seekable" to (((state?.actions ?: 0L) and PlaybackState.ACTION_SEEK_TO) != 0L)))
    }
    // Snapshot the session on the main thread. Decode only when the card requests art.
    fun artwork(version: Long): Callable<ByteArray?> {
        if (version != coverVersion || !resumed || !listening || !granted()) return Callable { null }
        val description = metadata?.description ?: return Callable { null }
        return Callable {
            val art = description.iconBitmap ?: description.iconUri?.let { uri ->
                if (Build.VERSION.SDK_INT >= 29 && uri.scheme == ContentResolver.SCHEME_CONTENT)
                    activity.contentResolver.loadThumbnail(uri, Size(320, 320), null)
                else null
            } ?: return@Callable null
            val ratio = 320.0 / maxOf(art.width, art.height)
            val thumb = if (ratio >= 1) art else Bitmap.createScaledBitmap(art,
                (art.width * ratio).toInt().coerceAtLeast(1), (art.height * ratio).toInt().coerceAtLeast(1), true)
            val output = ByteArrayOutputStream()
            if (thumb.compress(Bitmap.CompressFormat.JPEG, 90, output)) output.toByteArray() else null
        }
    }

    fun control(action: String, position: Long?, expectedTrack: Long?) {
        val player = active ?: throw HostError("unavailable", "没有播放会话")
        if (!resumed || !granted()) throw HostError("permission_missing", "请允许通知使用权")
        if (expectedTrack != null && trackVersion != expectedTrack)
            throw HostError("unavailable", "播放曲目已切换")
        val controls = player.transportControls
        when (action) {
            "toggle" -> if (player.playbackState?.state == PlaybackState.STATE_PLAYING) controls.pause() else controls.play()
            "next", "previous" -> {
                val flag = if (action == "next") PlaybackState.ACTION_SKIP_TO_NEXT else PlaybackState.ACTION_SKIP_TO_PREVIOUS
                if (((player.playbackState?.actions ?: 0L) and flag) == 0L)
                    throw HostError("unsupported", "播放器不支持切换曲目")
                if (action == "next") controls.skipToNext() else controls.skipToPrevious()
            }
            "seek" -> {
                val duration = player.metadata?.getLong(MediaMetadata.METADATA_KEY_DURATION) ?: 0L
                if (duration <= 0 || position == null || ((player.playbackState?.actions ?: 0L) and PlaybackState.ACTION_SEEK_TO) == 0L)
                    throw HostError("unsupported", "播放器不支持跳转")
                controls.seekTo(position.coerceIn(0L, duration))
            }
            else -> throw HostError("invalid_argument", "不支持的控制操作")
        }
    }
    fun resume(value: Boolean) { resumed = value; refresh() }
    override fun onListen(args: Any?, events: EventChannel.EventSink) { sink = events; refresh() }
    override fun onCancel(args: Any?) { sink = null; detach() }
}
