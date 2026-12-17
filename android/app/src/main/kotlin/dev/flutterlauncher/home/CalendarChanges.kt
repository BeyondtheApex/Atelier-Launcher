package dev.flutterlauncher.home

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.database.ContentObserver
import android.os.Handler
import android.os.Looper
import android.provider.CalendarContract
import io.flutter.plugin.common.EventChannel
import java.util.function.Consumer

internal class CalendarChanges(private val context: Context, private val preview: PreviewCalendar?,
                               private val audit: Consumer<String>) : EventChannel.StreamHandler {
    private val main = Handler(Looper.getMainLooper())
    private var resumed = false
    private var registered = false
    private var fixtureActive = false
    private var scheduled = false
    private var sink: EventChannel.EventSink? = null
    private val pulse = Runnable { if (fixtureActive) sink?.success(null) }
    private val notifyDart = Runnable {
        scheduled = false
        if (registered && sink != null) {
            if (granted()) sink?.success(null) else denied()
        }
    }
    private val observer = object : ContentObserver(main) {
        override fun onChange(selfChange: Boolean) {
            if (registered && !scheduled) {
                scheduled = true
                main.postDelayed(notifyDart, 250)
            }
        }
    }
    fun observing() = registered
    private fun granted() = context.checkSelfPermission(Manifest.permission.READ_CALENDAR) == PackageManager.PERMISSION_GRANTED

    private fun stop() {
        main.removeCallbacks(pulse)
        main.removeCallbacks(notifyDart)
        fixtureActive = false
        scheduled = false
        if (registered) context.contentResolver.unregisterContentObserver(observer)
        registered = false
    }

    private fun denied() {
        stop()
        audit.accept("permission_missing")
        sink?.error("permission_missing", "请授权读取日历", null)
    }

    fun setResumed(value: Boolean) {
        resumed = value
        if (!value) {
            if (registered || fixtureActive) audit.accept("paused")
            stop()
            return
        }
        val target = sink ?: return
        if (registered || fixtureActive) return
        if (preview?.simulated == true) {
            try { preview.requireAvailable() }
            catch (error: HostError) {
                audit.accept(error.code)
                target.error(error.code, error.message, null)
                return
            }
            fixtureActive = true
            audit.accept("ok")
            target.success(null)
            main.postDelayed(pulse, 250)
            return
        }
        if (!granted()) { denied(); return }
        try {
            context.contentResolver.registerContentObserver(CalendarContract.CONTENT_URI, true, observer)
            registered = true
            audit.accept("ok")
            target.success(null)
        } catch (_: SecurityException) { denied() }
    }

    override fun onListen(args: Any?, events: EventChannel.EventSink) {
        sink = events
        if (preview?.simulated != true && !granted()) denied() else setResumed(resumed)
    }

    override fun onCancel(args: Any?) {
        if (sink != null) audit.accept("cancelled")
        stop()
        sink = null
    }

    fun invalidate() {
        val target = sink
        onCancel(null)
        target?.endOfStream()
    }
}
