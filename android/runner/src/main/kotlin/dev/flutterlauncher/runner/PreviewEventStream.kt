package dev.flutterlauncher.runner

import android.os.Binder
import android.os.Handler
import android.os.Looper
import android.os.RemoteException
import dev.flutterlauncher.contract.ICalendarNotice
import dev.flutterlauncher.contract.IPreviewQueries
import dev.flutterlauncher.contract.IRunner
import io.flutter.plugin.common.EventChannel

internal class PreviewEventStream(private val peer: IPreviewQueries, private val homeUid: Int, val operation: String) : EventChannel.StreamHandler {
    private val directory get() = operation == "apps.watch" || operation == "shortcuts.watch"
    private val main = Handler(Looper.getMainLooper())
    private var active: Notice? = null

    @Volatile private var sink: EventChannel.EventSink? = null
    val listening get() = sink != null
    private var resumed = false

    fun setResumed(value: Boolean) {
        resumed = value
        if (!directory) return
        if (value) sink?.let { if (active == null) subscribe(it) } else unsubscribe()
    }

    private inner class Notice(val sink: EventChannel.EventSink) : ICalendarNotice.Stub() {
        private fun deliver(action: () -> Unit) {
            if (Binder.getCallingUid() != homeUid) throw SecurityException("Unexpected caller")
            main.post { if (active === this) action() }
        }
        override fun changed() = deliver { sink.success(null) }
        override fun failed(error: String) = deliver { sink.error(error, error, null) }
        override fun ended() = deliver { active = null; this@PreviewEventStream.sink = null; sink.endOfStream() }
    }

    override fun onListen(arguments: Any?, events: EventChannel.EventSink) {
        onCancel(null)
        sink = events
        if (!directory || resumed) subscribe(events)
    }

    private fun subscribe(events: EventChannel.EventSink) {
        val notice = Notice(events)
        active = notice
        try {
            if (operation == "calendar.watch") peer.watchCalendar(IRunner.PROTOCOL_VERSION, notice)
            else if (directory) peer.observeApps(IRunner.PROTOCOL_VERSION, operation, true, notice)
            else peer.observeStorage(IRunner.PROTOCOL_VERSION, operation, true, notice)
        }
        catch (_: RemoteException) {
            active = null
            sink = null
            events.error("preview_unavailable", "主包会话已结束", null)
            events.endOfStream()
        }
    }

    override fun onCancel(arguments: Any?) {
        sink = null
        unsubscribe()
    }

    private fun unsubscribe() {
        val notice = active ?: return
        active = null
        try {
            if (operation == "calendar.watch") peer.stopCalendar(IRunner.PROTOCOL_VERSION, notice)
            else if (directory) peer.observeApps(IRunner.PROTOCOL_VERSION, operation, false, notice)
            else peer.observeStorage(IRunner.PROTOCOL_VERSION, operation, false, notice)
        } catch (_: RemoteException) { }
    }
}
