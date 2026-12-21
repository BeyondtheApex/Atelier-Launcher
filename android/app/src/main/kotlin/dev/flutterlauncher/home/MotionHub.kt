package dev.flutterlauncher.home

import android.app.Service
import android.content.*
import android.hardware.*
import android.os.*
import dev.flutterlauncher.contract.IMotionClient
import dev.flutterlauncher.contract.IMotionHub

/** One registration per default physical source across Home, wallpaper and device previews. */
class MotionHub : Service() {
    private val worker = HandlerThread("launcher-motion")
    private lateinit var queue: Handler
    private lateinit var power: PowerManager
    private lateinit var manager: SensorManager
    private val feeds = mutableMapOf<Int, Source>()
    private val deaths = mutableMapOf<IBinder, IBinder.DeathRecipient>()
    private var thermal = 0
    private var thermalStop: (() -> Unit)? = null
    private val powerEvents = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) = refresh()
    }

    override fun onCreate() {
        super.onCreate()
        manager = getSystemService(SensorManager::class.java)!!
        power = getSystemService(PowerManager::class.java)!!
        worker.start()
        queue = Handler(worker.looper)
        registerReceiver(powerEvents, IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_OFF)
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(PowerManager.ACTION_POWER_SAVE_MODE_CHANGED)
        }, null, queue)
        if (Build.VERSION.SDK_INT >= 29) {
            val listener = PowerManager.OnThermalStatusChangedListener {
                thermal = it
                refresh()
            }
            power.addThermalStatusListener({ queue.post(it) }, listener)
            thermalStop = { power.removeThermalStatusListener(listener) }
        }
    }

    private fun refresh() = feeds.values.toList().forEach { it.configure() }

    private data class Reading(val timestamp: Long, val accuracy: Int, val values: FloatArray)
    private class Consumer(val peer: IMotionClient, val generation: Long, val period: Int, val gate: MotionGate?) {
        var waiting = false
        var pending: Reading? = null
        var next = 0L
    }

    private inner class Source(val sensor: Sensor) {
        val clients = mutableMapOf<IBinder, Consumer>()
        private var listener: SensorEventListener? = null
        var received = 0L
        var delivered = 0L
        var registered = 0
        var latest: Reading? = null

        // Some gravity sensors reset fusion when the last listener detaches.
        // Hand over on the same worker, ignoring callbacks from the old queue.
        fun setPeriod(period: Int) {
            val previous = listener
            if (period == 0) {
                listener = null
            } else {
                val next = object : SensorEventListener {
                    override fun onSensorChanged(event: SensorEvent) {
                        if (listener === this) sample(event)
                    }
                    override fun onAccuracyChanged(sensor: Sensor, accuracy: Int) = Unit
                }
                if (!runCatching { manager.registerListener(next, sensor, period, queue) }.getOrDefault(false)) return
                listener = next
            }
            registered = period
            if (previous != null) manager.unregisterListener(previous, sensor)
        }

        fun configure() {
            val reason = when {
                !power.isInteractive -> "screenOff"
                thermal >= 3 -> "thermal"
                power.isPowerSaveMode -> "powerSave"
                else -> "ok"
            }
            val minPeriod = when (reason) {
                "thermal" -> 66667
                "powerSave" -> 33333
                else -> 5000
            }
            val desired = if (reason == "screenOff" || clients.isEmpty()) 0
                else maxOf(minPeriod, clients.values.minOf { it.gate?.periodUs(it.period) ?: it.period })
                    .coerceAtMost(sensor.maxDelay.takeIf { it > 0 } ?: Int.MAX_VALUE)
            if (desired != registered) {
                setPeriod(desired)
                latest = null
                clients.values.forEach {
                    it.next = 0
                    if (desired == 0) {
                        it.pending = null
                        it.gate?.reset()
                    }
                }
            }
            clients.values.forEach { c ->
                runCatching { c.peer.state(sensor.type, c.generation, registered,
                    when {
                        registered == 0 && desired != 0 -> "unavailable"
                        reason == "ok" && c.gate?.idle == true -> "idle"
                        else -> reason
                    }, clients.size) }
            }
        }
        fun deliver(c: Consumer, r: Reading) {
            if (c.waiting) { c.pending = r; return }
            try {
                c.waiting = true
                delivered++
                c.peer.sample(sensor.type, c.generation, r.timestamp, r.accuracy, r.values)
            } catch (_: RemoteException) { queue.post { drop(c.peer.asBinder()) } }
        }
        private fun sample(event: SensorEvent) {
            if (registered == 0) return
            received++
            val ns = event.timestamp
            val v = event.values
            val change = sensor.reportingMode == Sensor.REPORTING_MODE_ON_CHANGE
            var reading: Reading? = if (change) Reading(ns, event.accuracy, v.copyOf()) else null
            if (change) latest = reading
            var rateChanged = false
            clients.values.forEach { c ->
                if (change || ns + 1000000L >= c.next) {
                    val gate = c.gate
                    if (gate != null) {
                        val idle = gate.idle
                        val send = v.size >= 3 && gate.accept(ns, v[0], v[1], v[2])
                        if (idle != gate.idle) rateChanged = true
                        if (!send) return@forEach
                    }
                    val step = maxOf(c.period, registered) * 1000L
                    c.next = if (c.next == 0L) ns + step else c.next + (1 + maxOf(0L, ns - c.next) / step) * step
                    val r = reading ?: Reading(ns, event.accuracy, v.copyOf()).also { reading = it }
                    deliver(c, r)
                }
            }
            if (rateChanged) configure()
        }
    }

    private fun drop(token: IBinder) {
        deaths.remove(token)?.let { runCatching { token.unlinkToDeath(it, 0) } }
        feeds.values.removeAll {
            if (it.clients.remove(token) != null) it.configure()
            it.clients.isEmpty()
        }
    }

    private val api = object : IMotionHub.Stub() {
        override fun configure(client: IMotionClient, type: Int, generation: Long, periodUs: Int, adaptive: Boolean) {
            queue.post {
                val token = client.asBinder()
                if (periodUs == 0) {
                    feeds[type]?.let {
                        it.clients.remove(token)
                        it.configure()
                        if (it.clients.isEmpty()) feeds.remove(type)
                    }
                    if (feeds.values.none { token in it.clients }) drop(token)
                    return@post
                }
                val sensor = manager.getDefaultSensor(type)
                if (sensor == null || !MotionSensors.supported(sensor) || periodUs < 5000) {
                    runCatching { client.state(type, generation, 0, "unavailable", 0) }
                    return@post
                }
                if (token !in deaths) {
                    val death = IBinder.DeathRecipient { queue.post { drop(token) } }
                    try { token.linkToDeath(death, 0) } catch (_: RemoteException) { return@post }
                    deaths[token] = death
                }
                val source = feeds.getOrPut(type) { Source(sensor) }
                val gate = if (adaptive) MotionSensors.motionGate(type) else null
                val consumer = Consumer(client, generation, periodUs, gate)
                source.clients[token] = consumer
                source.configure()
                source.latest?.let { source.deliver(consumer, it) }
            }
        }
        override fun consumed(client: IMotionClient, type: Int, generation: Long) {
            queue.post {
                val source = feeds[type] ?: return@post
                val c = source.clients[client.asBinder()] ?: return@post
                if (c.generation != generation) return@post
                c.waiting = false
                c.pending?.let { c.pending = null; source.deliver(c, it) }
            }
        }
        override fun release(client: IMotionClient) { queue.post { drop(client.asBinder()) } }
    }
    override fun dump(fd: java.io.FileDescriptor, writer: java.io.PrintWriter, args: Array<out String>) {
        val snapshot = java.util.concurrent.FutureTask {
            feeds.map { (type, s) ->
                "type=$type owners=${s.clients.size} hardwareUs=${s.registered} received=${s.received} submitted=${s.delivered} inFlight=${s.clients.values.count { it.waiting }} idle=${s.clients.values.count { it.gate?.idle == true }}"
            }
        }
        queue.post(snapshot)
        writer.println(snapshot.get(1, java.util.concurrent.TimeUnit.SECONDS))
    }

    override fun onBind(intent: Intent): IBinder = api
    override fun onDestroy() {
        unregisterReceiver(powerEvents)
        thermalStop?.invoke()
        queue.post {
            feeds.values.forEach { it.setPeriod(0) }
            feeds.clear()
            deaths.keys.toList().forEach(::drop)
        }
        worker.quitSafely()
        super.onDestroy()
    }
}
