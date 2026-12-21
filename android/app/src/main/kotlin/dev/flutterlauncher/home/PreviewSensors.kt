package dev.flutterlauncher.home

import android.content.Context
import android.hardware.Sensor
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.RemoteException
import dev.flutterlauncher.contract.IPreviewSensors
import dev.flutterlauncher.contract.ISensorNotice
import io.flutter.plugin.common.EventChannel
import io.flutter.plugin.common.MethodCall
import io.flutter.plugin.common.StandardMethodCodec
import org.json.JSONObject
import java.util.UUID
import java.util.concurrent.FutureTask
import kotlin.math.roundToLong

/** Both polling and push readers see the same session-owned handle and cursor. */
internal class PreviewSensors(
    private val context: Context, session: String, private val project: String,
    private val caps: ShellCapabilities, private val authenticate: () -> Unit, private val active: () -> Boolean
) : PreviewFixture(session, "sensors", R.string.preview_sensor_source, mapOf(
    FixtureMode.SAMPLE to R.string.preview_sensor_sample, FixtureMode.EMPTY to R.string.preview_sensor_empty,
    FixtureMode.DEVICE to R.string.preview_sensor_device, FixtureMode.DENIED to R.string.preview_contacts_denied,
    FixtureMode.MISSING to R.string.preview_contacts_missing
)), AutoCloseable {
    private val main = Handler(Looper.getMainLooper())
    private var device: MotionSensors? = null
    private data class Binding(val sub: SensorSubscription, val type: String, var hz: Double)
    private val bindings = mutableMapOf<String, Binding>()
    private val samples = mutableMapOf<String, Simulated>()
    private val watches = mutableMapOf<String, Watch>()
    private var resumed = false
    private var generation = 0L
    private var owner: IBinder? = null
    private var death: IBinder.DeathRecipient? = null

    private inner class Simulated(val sub: SensorSubscription) : Runnable {
        private var index = 0L
        override fun run() {
            if (!resumed || !samples.containsKey(sub.handle)) return
            index++
            sub.sample(android.os.SystemClock.elapsedRealtimeNanos(), 3, listOf((index % 8).toDouble(), 0.0, 9.81), false)
            main.postDelayed(this, (sub.periodUs + 999L) / 1000)
        }
        fun resume(value: Boolean) {
            main.removeCallbacks(this)
            sub.state(if (value && !sub.paused) "active" else "paused")
            if (value && !sub.paused) main.post(this)
        }
        fun stop() { main.removeCallbacks(this) }
    }

    // Only one sample per listener can be outstanding in Binder. The cursor ring remains independently readable.
    private inner class Watch(val handle: String, val remote: ISensorNotice) : EventChannel.EventSink {
        private var waiting = false
        private var latest: Map<*, *>? = null
        override fun success(value: Any?) {
            val row = value as Map<*, *>
            val state = row["state"] as? String
            try {
                if (state != null) { latest = null; remote.state(state); return }
                if (waiting) { latest = row; return }
                waiting = true
                remote.sample(row["cursor"] as Long, row["timestampNs"] as Long, row["accuracy"] as Int,
                    (row["values"] as List<*>).map { (it as Number).toDouble() }.toDoubleArray())
            } catch (_: RemoteException) { stop(handle) }
        }
        fun acknowledge() {
            waiting = false
            val buffered = latest
            latest = null
            if (buffered != null) success(buffered)
        }
        override fun error(code: String, message: String?, details: Any?) { runCatching { remote.state("unavailable") } }
        override fun endOfStream() { runCatching { remote.ended() } }
    }

    private fun <T> platform(action: () -> T): T {
        if (Looper.myLooper() == main.looper) return action()
        val task = FutureTask(action)
        main.post(task)
        return try { task.get() } catch (e: java.util.concurrent.ExecutionException) { throw e.cause ?: e }
    }

    fun connect(token: IBinder): IPreviewSensors = platform {
        if (!active()) throw HostError("preview_unavailable", "预览会话已结束")
        disconnect()
        val recipient = IBinder.DeathRecipient { main.post { if (owner == token) disconnect() } }
        token.linkToDeath(recipient, 0)
        owner = token
        death = recipient
        object : IPreviewSensors.Stub() {
            fun checked() {
                if (owner != token || !active()) throw HostError("preview_unavailable", "预览会话已结束")
            }
            fun reply(delayed: Boolean = false, action: () -> Any?): Bundle {
                authenticate()
                return try {
                    val source = platform { checked(); generation to (delayed && mode == FixtureMode.SLOW) }
                    if (source.second) android.os.SystemClock.sleep(250)
                    platform {
                        checked()
                        if (source.first != generation) throw HostError("cancelled", "数据来源已变更")
                        val value = action()
                        Bundle().apply {
                            val encoded = StandardMethodCodec.INSTANCE.encodeSuccessEnvelope(value)
                            if (encoded.position() > 256 * 1024) throw HostError("too_large", "传感器响应过大")
                            encoded.flip()
                            putByteArray("value", ByteArray(encoded.remaining()).also { encoded.get(it) })
                            putLong("generation", generation)
                        }
                    }
                } catch (e: Exception) {
                    val error = HostError.from(e)
                    Bundle().apply { putString("error", error.code); putString("message", error.message) }
                }
            }
            override fun request(operation: String, arguments: String) = reply(delayed = operation != "sensors.unsubscribe") {
                require(operation in operations && arguments.length <= 2048)
                val legacy = operation == "sensors.accelerometer"
                val args = jsonValue(JSONObject(arguments)) as Map<*, *>
                val spec = HostOperations.get(context).describe(operation)
                OperationSchema.arguments(spec, args)
                var outcome = "ok"
                try {
                    if (spec["declaration"] == true && !caps.allows(operation)) throw HostError("undeclared", operation)
                    val call = if (legacy) MethodCall("sensors.subscribe", mapOf("type" to sensorType, "hz" to 15.0))
                        else MethodCall(operation, args)
                    val value = if (operation == "sensors.unsubscribe") { stop(requireNotNull(call.argument("handle"))); null }
                        else if (simulated) { requireAvailable(); fixture(call) } else real(call)
                    if (call.method == "sensors.subscribe") {
                        val id = (value as Map<*, *>)["handle"] as String
                        val sub = samples[id]?.sub ?: requireNotNull(device).subscription(id)
                        bindings[id] = Binding(sub, requireNotNull(call.argument("type")),
                            requireNotNull(call.argument<Number>("hz")).toDouble())
                    } else if (call.method == "sensors.configure") {
                        call.argument<Number>("hz")?.let { bindings[call.argument<String>("handle")]?.hz = it.toDouble() }
                    }
                    if (legacy) value else OperationSchema.result(spec, value)
                } catch (e: Exception) {
                    outcome = HostError.from(e).code
                    throw e
                } finally {
                    if (operation != "sensors.events" || outcome != "ok")
                        AccessJournal.record(context, project, scope, operation, outcome, null)
                }
            }
            override fun listen(handle: String, enabled: Boolean, listener: ISensorNotice) = reply {
                val sub = bindings[handle]?.sub ?: throw HostError("subscription_closed", handle)
                if (enabled) {
                    val watch = Watch(handle, listener)
                    watches.put(handle, watch)?.endOfStream()
                    sub.onListen(null, watch)
                } else if (watches[handle]?.remote?.asBinder() == listener.asBinder()) {
                    watches.remove(handle)
                    sub.onCancel(null)
                }
                null
            }
            override fun acknowledge(handle: String, listener: ISensorNotice) {
                authenticate()
                main.post { if (owner == token) watches[handle]?.takeIf { it.remote.asBinder() == listener.asBinder() }?.acknowledge() }
            }
            override fun resumed(value: Boolean) {
                authenticate()
                main.post {
                    if (owner == token && resumed != value) {
                        resumed = value
                        device?.setResumed(value)
                        samples.values.forEach { it.resume(value) }
                    }
                }
            }
        }
    }

    private fun hardware() = device ?: MotionSensors(context, null).also { device = it; it.setResumed(resumed) }

    private fun real(call: MethodCall): Any {
        if (call.method == "sensors.subscribe" && bindings.size >= 32) throw HostError("resource_limit", "订阅已满")
        return requireNotNull(hardware().handle(call))
    }

    private fun samplePeriod(hz: Double) = (1e6 / hz).roundToLong().coerceIn(5000, 1000000).toInt()

    override fun fixture(call: MethodCall): Any = when (call.method) {
        "sensors.list" -> if (mode == FixtureMode.EMPTY) emptyList() else listOf(mapOf("type" to sensorType,
            "name" to "Preview accelerometer", "minDelayUs" to 5000, "maxDelayUs" to 1000000,
            "reportingMode" to 0, "resolution" to 0.01, "maxRange" to 20.0, "powerMa" to 0.0,
            "defaultSensor" to true, "supported" to true))
        "sensors.subscribe" -> {
            if (mode == FixtureMode.EMPTY || call.argument<String>("type") != sensorType) throw HostError("sensor_unavailable", sensorType)
            val hz = requireNotNull(call.argument<Number>("hz")).toDouble()
            if (!hz.isFinite() || hz <= 0) throw HostError("invalid_argument", "采样频率必须大于零")
            if (bindings.size >= 32) throw HostError("resource_limit", "订阅已满")
            val sub = SensorSubscription(UUID.randomUUID().toString(), samplePeriod(hz), null, null,
                if (call.argument<Boolean>("adaptive") == true) MotionSensors.motionGate(Sensor.TYPE_ACCELEROMETER) else null)
            samples[sub.handle] = Simulated(sub).also { it.resume(resumed) }
            sub.description(sensorType, false)
        }
        else -> {
            val sub = samples[call.argument<String>("handle")]?.sub ?: throw HostError("subscription_closed", "订阅已结束")
            if (call.method == "sensors.configure") {
                call.argument<Number>("hz")?.toDouble()?.let {
                    require(it.isFinite() && it > 0)
                    sub.changePeriod(samplePeriod(it))
                }
                call.argument<Boolean>("paused")?.let { sub.paused = it }
                samples.getValue(sub.handle).resume(resumed)
            }
            if (call.method != "sensors.events") sub.description(sensorType, false) +
                mapOf("observedHz" to sub.observedHz(), "source" to "fixture")
            else {
                val limit = call.argument<Number>("limit")?.toLong() ?: 64
                if (limit !in 1..64) throw HostError("invalid_argument", "每页应为 1 至 64 条")
                sub.read(call.argument<Number>("after")?.toLong() ?: 0, limit.toInt())
            }
        }
    }

    private fun stop(handle: String) {
        watches.remove(handle)
        samples.remove(handle)?.stop()
        device?.detach(handle)
        bindings.remove(handle)?.sub?.close()
    }

    override fun invalidate() {
        generation++
        samples.values.forEach { it.stop() }
        samples.clear()
        for ((id, binding) in bindings.toMap()) {
            device?.detach(id)
            binding.sub.resetSource()
        }
        device = null
    }

    override fun onSelected() {
        // Dart owns the handles and EventChannels. Only their producer changes.
        for ((id, binding) in bindings.toMap()) {
            val (sub, type, hz) = binding
            try {
                if (!simulated) {
                    hardware().subscribe(type, hz, null, sub)
                    AccessJournal.record(context, project, scope, "sensors.subscribe", "ok", null)
                } else {
                    requireAvailable()
                    if (mode == FixtureMode.EMPTY || type != sensorType) throw HostError("sensor_unavailable", type)
                    sub.changePeriod(samplePeriod(hz))
                    samples[id] = Simulated(sub).also { it.resume(resumed) }
                }
            } catch (error: HostError) {
                sub.state("unavailable")
                AccessJournal.record(context, project, scope, "sensors.subscribe", error.code, null)
            }
        }
    }
    private fun disconnect() {
        death?.let { runCatching { owner?.unlinkToDeath(it, 0) } }
        death = null
        owner = null
        resumed = false
        bindings.keys.toList().forEach(::stop)
        watches.clear()
        invalidate()
    }
    override fun close() = platform(::disconnect)

    // Read with calendar observer state on the host platform thread.
    fun handleCount() = bindings.size
    fun hardwareCount() = device?.hardwareCount() ?: 0

    private companion object {
        const val sensorType = Sensor.STRING_TYPE_ACCELEROMETER
        val operations = setOf("sensors.list", "sensors.subscribe", "sensors.events", "sensors.configure", "sensors.status", "sensors.unsubscribe", "sensors.accelerometer")
    }
}
