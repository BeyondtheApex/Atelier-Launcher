package dev.flutterlauncher.contract

import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.view.FrameMetrics
import android.view.Window

/** A bounded sample belongs to one engine revision. Record on the owning UID without per-frame IPC. */
open class WindowFrameMetrics(@JvmField val session: String) {
    private val created = SystemClock.elapsedRealtimeNanos()
    private var kind = "coldHome"
    private var firstFrameMicros = 0L
    private var compileMicros = 0L
    private var returnStarted = 0L
    private var returns = 0L
    private var lastReturnMicros = 0L
    private var drops = 0
    private var revisionNanos = 0L
    private var revisionWallMicros = 0L
    private var collector: HandlerThread? = null
    private val window = Samples()
    private val build = Samples()
    private val raster = Samples()
    private val total = Samples()

    private class Samples {
        private val values = LongArray(240)
        private var cursor = 0
        private var count = 0L
        fun add(value: Long) {
            values[cursor] = value
            cursor = (cursor + 1) % values.size
            count++
        }
        fun reset() { cursor = 0; count = 0 }
        fun snapshot(): Map<String, Any> {
            val n = minOf(count, values.size.toLong()).toInt()
            if (n == 0) return mapOf("count" to 0, "samples" to 0)
            val sorted = values.copyOf(n).apply { sort() }
            return mapOf("count" to count, "samples" to n, "p50Micros" to sorted[(n-1)/2],
                "p95Micros" to sorted[(95*n+99)/100-1], "maxMicros" to sorted.last())
        }
    }

    private val listener = Window.OnFrameMetricsAvailableListener { _, frame, lost ->
        val elapsed = frame.getMetric(FrameMetrics.TOTAL_DURATION)
        val vsync = frame.getMetric(FrameMetrics.INTENDED_VSYNC_TIMESTAMP)
        synchronized(this) {
            if (elapsed >= 0 && vsync >= revisionNanos) {
                drops += lost
                window.add(elapsed / 1000)
                if (returnStarted != 0L && vsync >= returnStarted) {
                    lastReturnMicros = (vsync + elapsed - returnStarted) / 1000
                    returns++
                    returnStarted = 0L
                }
            }
        }
    }

    fun start(target: Window) {
        if (collector != null) return
        val thread = HandlerThread("window-frame-metrics").apply { start() }
        collector = thread
        target.addOnFrameMetricsAvailableListener(listener, Handler(thread.looper))
    }
    fun stop(target: Window) {
        val thread = collector ?: return
        target.removeOnFrameMetricsAvailableListener(listener)
        thread.quitSafely()
        collector = null
    }

    @Synchronized fun flutterTimings(batch: LongArray) {
        require(batch.size % 4 == 0 && batch.size <= 4 * 240) { "无效的帧采样" }
        for (i in batch.indices step 4) {
            if (batch[i] < 0 || batch[i+1] < 0 || batch[i+2] < 0 || batch[i+3] < revisionWallMicros) continue
            build.add(batch[i])
            raster.add(batch[i+1])
            total.add(batch[i+2])
        }
    }
    @Synchronized fun revisionChanged() {
        revisionNanos = System.nanoTime()
        revisionWallMicros = System.currentTimeMillis() * 1000
        window.reset(); build.reset(); raster.reset(); total.reset()
        drops = 0
    }
    @Synchronized fun frames(): Map<String, Any> = mapOf("session" to session, "window" to window.snapshot(),
        "windowCallbackDrops" to drops, "flutterBuild" to build.snapshot(), "flutterRaster" to raster.snapshot(),
        "flutterTotal" to total.snapshot())
    @Synchronized fun launch(kind: String, compileMicros: Long) { this.kind = kind; this.compileMicros = compileMicros }
    @Synchronized fun displayed() {
        if (firstFrameMicros == 0L) firstFrameMicros = (SystemClock.elapsedRealtimeNanos() - created) / 1000
    }
    @Synchronized fun returning() {
        if (firstFrameMicros != 0L && returnStarted == 0L) returnStarted = System.nanoTime()
    }
    @Synchronized fun paused() { returnStarted = 0L }
    @Synchronized fun startup(): MutableMap<String, Any> = linkedMapOf<String, Any>(
        "session" to session, "kind" to kind, "returns" to returns).apply {
        if (firstFrameMicros != 0L) put("activityToFlutterFrameMicros", firstFrameMicros)
        if (compileMicros > 0L) put("compileMicros", compileMicros)
        if (returns > 0L) put("lastReturnToWindowFrameMicros", lastReturnMicros)
    }
}
