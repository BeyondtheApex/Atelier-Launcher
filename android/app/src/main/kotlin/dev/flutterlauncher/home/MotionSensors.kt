package dev.flutterlauncher.home

import android.content.*
import android.os.*
import dev.flutterlauncher.contract.IMotionClient
import dev.flutterlauncher.contract.IMotionHub
import android.hardware.Sensor
import android.hardware.SensorManager
import io.flutter.plugin.common.BinaryMessenger
import io.flutter.plugin.common.EventChannel
import java.util.UUID
import kotlin.math.roundToLong

/** Engine-owned handles. The bound service arbitrates actual device demand. */
internal class MotionSensors(context: Context, private val messenger: BinaryMessenger?) : EventChannel.StreamHandler {
    private val manager = requireNotNull(context.getSystemService(SensorManager::class.java))
    private val feeds = mutableMapOf<Int, Feed>()
    private val owners = mutableMapOf<String, Feed>()
    private var resumed = false
    private var legacyHandle: String? = null

    fun handle(call: io.flutter.plugin.common.MethodCall): Any? {
        fun id(): String = requireNotNull(call.argument("handle"))
        return when (call.method) {
            "sensors.list" -> list()
            "sensors.subscribe" -> subscribe(requireNotNull(call.argument("type")),
                requireNotNull(call.argument<Number>("hz")).toDouble(), null,
                adaptive = call.argument<Boolean>("adaptive") == true)
            "sensors.events" -> read(id(), call.argument<Number>("after")?.toLong() ?: 0,
                call.argument<Number>("limit")?.toLong() ?: 64)
            "sensors.configure" -> update(id(), call.argument<Number>("hz")?.toDouble(), call.argument("paused"))
            "sensors.status" -> status(id())
            "sensors.unsubscribe" -> { unsubscribe(id()); null }
            else -> throw HostError("unsupported", call.method)
        }
    }

    fun handleCount() = owners.size
    fun hardwareCount() = feeds.values.count { it.hardwarePeriod != 0 }

    private val app = context.applicationContext
    private val main = Handler(Looper.getMainLooper())
    private var generation = 0L
    private var hub: IMotionHub? = null
    private var bound = false
    private val listener = object : IMotionClient.Stub() {
        override fun state(type: Int, generation: Long, periodUs: Int, reason: String, owners: Int) {
            main.post {
                val feed = feeds[type]?.takeIf { it.version == generation } ?: return@post
                feed.hardwarePeriod = periodUs
                if (periodUs == 0) feed.lastValues = null
                feed.reason = reason
                feed.owners = owners
                feed.notifyState()
            }
        }
        override fun sample(type: Int, generation: Long, timestampNs: Long, accuracy: Int, values: FloatArray) {
            main.post {
                val feed = feeds[type]?.takeIf { it.version == generation } ?: return@post
                if (feed.hardwarePeriod != 0) feed.sample(timestampNs, accuracy, values.map { it.toDouble() })
                runCatching { hub?.consumed(this, type, generation) }
            }
        }
    }
    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName, service: IBinder) {
            if (!bound) return
            hub = IMotionHub.Stub.asInterface(service)
            feeds.values.forEach { it.configure(true) }
        }
        override fun onServiceDisconnected(name: ComponentName) {
            hub = null
            feeds.values.forEach { it.disconnected() }
        }
        override fun onBindingDied(name: ComponentName) {
            onServiceDisconnected(name)
            unbind()
            feeds.values.forEach { it.configure(true) }
        }
    }
    private fun unbind() {
        if (!bound) return
        runCatching { hub?.release(listener) }
        hub = null
        bound = false
        app.unbindService(connection)
    }

    fun list(): List<Map<String, Any>> = manager.getSensorList(Sensor.TYPE_ALL).map { sensor ->
        mapOf("type" to sensor.stringType, "name" to sensor.name, "minDelayUs" to sensor.minDelay,
            "maxDelayUs" to sensor.maxDelay, "reportingMode" to sensor.reportingMode,
            "resolution" to sensor.resolution.toDouble(), "maxRange" to sensor.maximumRange.toDouble(),
            "powerMa" to sensor.power.toDouble(), "defaultSensor" to (sensor == manager.getDefaultSensor(sensor.type)),
            "wakeUp" to sensor.isWakeUpSensor, "vendor" to sensor.vendor, "version" to sensor.version,
            "supported" to supported(sensor))
    }

    private fun period(sensor: Sensor, hz: Double): Int {
        if (!hz.isFinite() || hz <= 0) throw HostError("invalid_argument", "采样频率必须大于零")
        val fastest = maxOf(5000, sensor.minDelay)
        val slowest = if (sensor.maxDelay > 0) maxOf(fastest, sensor.maxDelay) else Int.MAX_VALUE
        return (1e6 / hz).roundToLong().coerceIn(fastest.toLong(), slowest.toLong()).toInt()
    }

    private fun resolve(type: String): Sensor {
        val item = manager.getSensorList(Sensor.TYPE_ALL).firstOrNull { it.stringType == type }
        val sensor = item?.let { manager.getDefaultSensor(it.type) } ?: throw HostError("sensor_unavailable", "设备没有可用的 $type")
        if (!supported(sensor)) throw HostError("unsupported", "宿主没有开放该传感器类型")
        return sensor
    }

    fun subscribe(type: String, hz: Double, legacy: EventChannel.EventSink?,
                  existing: SensorSubscription? = null, adaptive: Boolean = false): Map<String, Any> {
        val normalHandles = owners.size - (if (legacyHandle == null) 0 else 1)
        if (legacy == null && normalHandles >= 32) throw HostError("resource_limit", "此引擎最多同时打开 32 个传感器订阅")
        val sensor = resolve(type)
        val period = period(sensor, hz)
        val id = existing?.handle ?: UUID.randomUUID().toString()
        val sub = existing ?: SensorSubscription(id, period, messenger, legacy,
            if (adaptive) motionGate(sensor.type) else null)
        val feed = feeds.getOrPut(sensor.type) { Feed(sensor) }
        sub.changePeriod(period)
        owners[id] = feed
        feed.clients[id] = sub
        if (!feed.configure(force = sub.gate != null && feed.adaptive)) {
            detach(id)
            if (existing == null) sub.close()
            throw HostError("sensor_unavailable", "系统未能注册 $type")
        }
        feed.lastValues?.let { sub.sample(feed.lastTimestamp, feed.lastAccuracy, it, true) }
        return sub.description(type, feed.onChange)
    }

    fun subscription(id: String) = owners[id]?.clients?.get(id)
        ?: throw HostError("subscription_closed", "订阅已结束或属于其他引擎")

    fun read(id: String, after: Long, limit: Long): Map<String, Any> {
        val sub = subscription(id)
        if (limit !in 1..64) throw HostError("invalid_argument", "每页应为 1 至 64 条")
        return sub.read(after, limit.toInt())
    }

    fun unsubscribe(id: String) { detach(id)?.close() }

    fun detach(id: String): SensorSubscription? {
        val feed = owners.remove(id) ?: return null
        val sub = feed.clients.remove(id)
        feed.configure()
        if (feed.clients.isEmpty()) feeds.remove(feed.sensor.type)
        if (feeds.isEmpty()) unbind()
        return sub
    }

    fun setResumed(value: Boolean) {
        if (resumed == value) return
        resumed = value
        feeds.values.forEach { it.configure() }
    }

    fun clear() {
        feeds.values.forEach { feed ->
            feed.clients.values.forEach { it.close() }
            feed.clients.clear()
            feed.configure()
        }
        unbind()
        owners.clear()
        feeds.clear()
        legacyHandle = null
    }

    override fun onListen(args: Any?, events: EventChannel.EventSink) {
        onCancel(null)
        try { legacyHandle = subscribe(Sensor.STRING_TYPE_ACCELEROMETER, 15.0, events)["handle"] as String }
        catch (error: HostError) {
            events.error(error.code, error.message, null)
            events.endOfStream()
        }
    }

    override fun onCancel(args: Any?) {
        legacyHandle?.let(::unsubscribe)
        legacyHandle = null
    }

    private inner class Feed(val sensor: Sensor) {
        val onChange = sensor.reportingMode == Sensor.REPORTING_MODE_ON_CHANGE
        val clients = linkedMapOf<String, SensorSubscription>()
        var received = 0L
        var hardwarePeriod = 0
        var lastTimestamp = 0L
        var lastAccuracy = 0
        var lastValues: List<Double>? = null

        var version = 0L
        var requested = 0
        var adaptive = false
        var owners = 0
        var reason = "paused"
        fun notifyState() {
            clients.values.forEach { sub ->
                sub.state(when {
                    !resumed || sub.paused || reason == "screenOff" -> "paused"
                    hardwarePeriod > 0 -> "active"
                    reason == "unavailable" -> "unavailable"
                    else -> "connecting"
                })
            }
        }
        fun disconnected() {
            version = ++generation
            hardwarePeriod = 0
            reason = "disconnected"
            lastValues = null
            notifyState()
        }
        fun configure(force: Boolean = false): Boolean {
            val active = if (resumed) clients.values.filterNot { it.paused } else emptyList()
            val desired = active.minOfOrNull { it.periodUs } ?: 0
            // The shared Binder feed must preserve every continuous reader's cadence.
            val canThrottle = desired > 0 && active.all { it.gate != null }
            if (desired != requested || adaptive != canThrottle || force) {
                adaptive = canThrottle
                active.forEach { it.gate?.reset() }
                requested = desired
                version = ++generation
                lastValues = null
                if (desired == 0) {
                    reason = "paused"
                    hardwarePeriod = 0
                    owners = 0
                } else if (!bound) {
                    bound = app.bindService(Intent(app, MotionHub::class.java), connection, Context.BIND_AUTO_CREATE)
                    if (!bound) return false
                }
                if (desired > 0 && hardwarePeriod == 0) reason = "connecting"
                try { hub?.configure(listener, sensor.type, version, desired, adaptive) }
                catch (_: RemoteException) { disconnected() }
            }
            notifyState()
            return true
        }
        fun sample(timestamp: Long, accuracy: Int, values: List<Double>) {
            received++
            if (onChange) {
                lastValues = values
                lastTimestamp = timestamp
                lastAccuracy = accuracy
            }
            clients.values.forEach { sub ->
                if (sub.paused) return@forEach
                // Mixed handles in this engine still suppress idle EventChannel messages.
                if (!adaptive && sub.gate?.accept(timestamp, values) == false) return@forEach
                sub.sample(timestamp, accuracy, values, onChange)
            }
        }
    }

    fun update(id: String, hz: Double?, paused: Boolean?): Map<String, Any> {
        val sub = subscription(id)
        val feed = owners.getValue(id)
        val sensor = feed.sensor
        if (hz != null) sub.changePeriod(period(sensor, hz))
        val wake = sub.paused && paused == false
        if (paused != null) sub.paused = paused
        if (!feed.configure(force = wake && feed.adaptive)) throw HostError("sensor_unavailable", sensor.stringType)
        if (wake) feed.lastValues?.let { sub.sample(feed.lastTimestamp, feed.lastAccuracy, it, true) }
        return sub.description(sensor.stringType, feed.onChange)
    }
    fun status(id: String): Map<String, Any> {
        val sub = subscription(id)
        val feed = owners.getValue(id)
        return sub.description(feed.sensor.stringType, feed.onChange) + mapOf(
            "received" to feed.received, "source" to feed.sensor.name, "hardwarePeriodUs" to feed.hardwarePeriod,
            "owners" to feed.owners,
            "reason" to (if (sub.gate?.idle == true && feed.reason == "ok") "idle" else feed.reason),
            "observedHz" to sub.observedHz())
    }

    companion object {
        fun motionGate(type: Int) = when (type) {
            Sensor.TYPE_GRAVITY -> MotionGate(.015f)
            Sensor.TYPE_ACCELEROMETER -> MotionGate(.04f)
            else -> throw HostError("invalid_argument", "自适应采样仅支持重力和加速度计")
        }
        fun supported(sensor: Sensor) = sensor.type in allowed && sensor.reportingMode in
            setOf(Sensor.REPORTING_MODE_CONTINUOUS, Sensor.REPORTING_MODE_ON_CHANGE)
        val allowed = setOf(Sensor.TYPE_ACCELEROMETER, Sensor.TYPE_GYROSCOPE, Sensor.TYPE_GRAVITY,
            Sensor.TYPE_LINEAR_ACCELERATION, Sensor.TYPE_ROTATION_VECTOR, Sensor.TYPE_GAME_ROTATION_VECTOR,
            Sensor.TYPE_GEOMAGNETIC_ROTATION_VECTOR, Sensor.TYPE_MAGNETIC_FIELD, Sensor.TYPE_ORIENTATION,
            Sensor.TYPE_ACCELEROMETER_UNCALIBRATED, Sensor.TYPE_MAGNETIC_FIELD_UNCALIBRATED,
            Sensor.TYPE_GYROSCOPE_UNCALIBRATED, Sensor.TYPE_LIGHT, Sensor.TYPE_PRESSURE,
            Sensor.TYPE_PROXIMITY, Sensor.TYPE_RELATIVE_HUMIDITY, Sensor.TYPE_AMBIENT_TEMPERATURE)
    }
}
