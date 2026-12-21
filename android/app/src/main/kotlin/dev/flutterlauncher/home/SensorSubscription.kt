package dev.flutterlauncher.home

import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import io.flutter.plugin.common.BinaryMessenger
import io.flutter.plugin.common.EventChannel
import java.util.ArrayDeque

/** Push and cursor readers consume the same bounded history independently. */
internal class SensorSubscription(
    val handle: String, var periodUs: Int, messenger: BinaryMessenger?, legacySink: EventChannel.EventSink?,
    val gate: MotionGate? = null
) : EventChannel.StreamHandler {
    var paused = false
    fun changePeriod(period: Int) {
        if (periodUs == period) return
        periodUs = period
        stateStart = sequence
        nextSampleNs = 0L
        cancelPending()
    }
    private var firstNs = 0L
    private var latestNs = 0L
    fun observedHz(): Double {
        val count = sequence - stateStart
        if (count < 2 || state != "active" || latestNs <= firstNs) return 0.0
        return (count - 1) * 1e9 / (latestNs - firstNs)
    }
    private val legacy = legacySink != null
    private val channel = if (legacy || messenger == null) null else EventChannel(messenger, "dev.flutterlauncher/sensors/$handle")
    private var sink = legacySink
    private var state = "paused"
    private var sequence = 0L
    private var stateStart = 0L
    private var nextSampleNs = 0L
    private var nextChangeMs = 0L
    private var pendingTimestamp = 0L
    private var pendingAccuracy = 0
    private var pendingValues: List<Double>? = null
    private data class Reading(val cursor: Long, val timestamp: Long, val accuracy: Int, val values: List<Double>) {
        fun row() = mapOf("cursor" to cursor, "timestampNs" to timestamp, "accuracy" to accuracy, "values" to values)
    }
    private val history = ArrayDeque<Reading>()
    private val flushChange = Runnable {
        pendingValues?.let {
            pendingValues = null
            nextChangeMs = SystemClock.uptimeMillis() + (periodUs + 999L) / 1000
            deliver(pendingTimestamp, pendingAccuracy, it)
        }
    }

    init { channel?.setStreamHandler(this) }

    fun description(type: String, onChange: Boolean): Map<String, Any> = mapOf(
        "handle" to handle, "type" to type, "periodUs" to periodUs,
        "hasSample" to (state == "active" && sequence > stateStart), "lastTimestampNs" to latestNs,
        "mode" to if (onChange) "onChange" else "continuous", "state" to state, "adaptive" to (gate != null))

    // Keep the cursor monotonic for existing polling clients, without exposing
    // readings from the previous source after the user switches away from it.
    fun resetSource() {
        state("paused")
        history.clear()
        latestNs = 0
        stateStart = sequence
        nextSampleNs = 0
        cancelPending()
    }

    fun state(value: String) {
        if (state == value) return
        gate?.reset()
        state = value
        nextSampleNs = 0
        stateStart = sequence
        cancelPending()
        if (!legacy) sink?.success(mapOf("state" to state))
        else if (value == "unavailable") sink?.error("sensor_unavailable", "无法启动加速度计", null)
    }

    fun sample(timestamp: Long, accuracy: Int, values: List<Double>, onChange: Boolean) {
        if (paused || state != "active") return
        if (onChange) {
            val scheduled = pendingValues != null
            pendingValues = values
            pendingTimestamp = timestamp
            pendingAccuracy = accuracy
            if (!scheduled) {
                if (SystemClock.uptimeMillis() >= nextChangeMs) flushChange.run()
                else main.postAtTime(flushChange, nextChangeMs)
            }
            return
        }
        val interval = periodUs * 1000L
        if (timestamp + minOf(interval / 10, 1_000_000) < nextSampleNs) return
        nextSampleNs = if (nextSampleNs == 0L) timestamp + interval
            else nextSampleNs + (1 + maxOf(0L, timestamp - nextSampleNs) / interval) * interval
        deliver(timestamp, accuracy, values)
    }

    private fun cancelPending() {
        main.removeCallbacks(flushChange)
        pendingValues = null
        nextChangeMs = 0
    }

    private fun deliver(timestamp: Long, accuracy: Int, values: List<Double>) {
        if (legacy) {
            sink?.success(listOf(timestamp, values[0], values[1], values[2]))
            return
        }
        if (sequence == stateStart) firstNs = timestamp
        latestNs = timestamp
        sequence++
        val sample = Reading(sequence, timestamp, accuracy, values)
        if (history.size == 64) history.removeFirst()
        history.addLast(sample)
        sink?.success(sample.row())
    }

    fun read(after: Long, limit: Int): Map<String, Any> {
        if (after !in 0..sequence || limit !in 1..64) throw HostError("invalid_argument", "采样游标或分页数量无效")
        val samples = history.asSequence().filter { it.cursor > after }.take(limit).map { it.row() }.toList()
        return mapOf("state" to state, "observedHz" to observedHz(), "samples" to samples, "cursor" to (samples.lastOrNull()?.get("cursor") ?: after),
            "dropped" to maxOf(0L, sequence - history.size - after))
    }

    override fun onListen(args: Any?, events: EventChannel.EventSink) {
        sink = events
        events.success(mapOf("state" to state))
        if (state == "active" && sequence > stateStart) events.success(history.last.row())
    }

    override fun onCancel(args: Any?) { sink = null }

    fun close() {
        cancelPending()
        if (!legacy) sink?.endOfStream()
        channel?.setStreamHandler(null)
        sink = null
        history.clear()
    }

    private companion object { val main = Handler(Looper.getMainLooper()) }
}
