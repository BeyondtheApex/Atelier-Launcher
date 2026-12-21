package dev.flutterlauncher.contract

import android.app.Activity
import android.content.Context
import android.os.*
import android.view.WindowManager
import io.flutter.plugin.common.BinaryMessenger
import io.flutter.plugin.common.MethodChannel
import java.util.concurrent.atomic.AtomicLong

/** Endpoints discovered by LayerRouter talk directly. No frame payload goes through the router. */
internal class LayerBuffers(
    private val context: Context, messenger: BinaryMessenger, private val role: String,
    private val project: String, private val surface: () -> Map<String, Any>
) {
    private val channel = MethodChannel(messenger, "dev.flutterlauncher/buffers")
    lateinit var receiver: Messenger
    private var peer: Messenger? = null
    private val slots = mutableMapOf<String, Slot>()
    private val main = Handler(Looper.getMainLooper())
    private companion object {
        val ids = AtomicLong(1)
        const val DISCOVER = 10
        const val OFFER = 11
        const val DATA = 12
        const val ACK = 13
        const val END = 14
        const val WATCH = 15
    }

    @Suppress("DEPRECATION")
    private val display = (context as? Activity)?.window?.decorView?.display
        ?: context.getSystemService(WindowManager::class.java)!!.defaultDisplay
    val displayId = (surface()["displayId"] as? Int) ?: display.displayId

    private fun info(): Map<String, Any> {
        val before = SystemClock.elapsedRealtimeNanos()
        val uptime = System.nanoTime()
        val after = SystemClock.elapsedRealtimeNanos()
        return mapOf("target" to role, "connected" to (peer != null), "protocol" to 1,
            "shared" to LayerMemory.available, "displayId" to displayId, "rotation" to display.rotation,
            "refreshHz" to display.refreshRate.toDouble(), "density" to context.resources.displayMetrics.density.toDouble(),
            "elapsedNs" to after, "uptimeNs" to uptime, "uncertaintyNs" to after - before) + surface()
    }

    private inner class Slot(val name: String, val writer: Boolean, val bytes: Int, val capacity: Int,
                             val shared: Boolean, val allowedProject: String?) {
        val id = ids.getAndIncrement()
        val epoch = SystemClock.elapsedRealtimeNanos()
        var remote = 0L
        var descriptor: ParcelFileDescriptor? = null
        var subscribed = false
        var sending = false
        var pending = false
        var latest: ByteArray? = null
        var deliveries = 0L
        var merges = 0L
        var since = 0L
        var interval = 0L
        val retry = Runnable { flush() }

        fun send(code: Int, data: ByteArray? = null) {
            val target = peer ?: return
            val message = Message.obtain(null, code)
            message.replyTo = receiver
            message.data = Bundle().apply {
                putString("name", name)
                putLong("from", epoch)
                putLong("to", remote)
                if (code == DISCOVER || code == OFFER) {
                    putString("project", project)
                    putString("accept", allowedProject)
                    putBoolean("write", writer)
                    putBoolean("shared", shared)
                    putInt("display", displayId)
                    putInt("size", bytes)
                    putInt("capacity", capacity)
                }
                // A same-process Messenger passes the actual object. Give the
                // reader its own descriptor so closing it cannot break reattach.
                if (code == OFFER) putParcelable("fd",
                    if (target.binder is Binder) descriptor?.dup() else descriptor)
                if (code == WATCH) putBoolean("watch", subscribed)
                if (data != null) putByteArray("payload", data)
            }
            try { target.send(message) } catch (_: RemoteException) { disconnect() }
        }

        fun event(kind: String, data: Any? = null) {
            channel.invokeMethod(kind, listOf(id, remote, data))
        }

        fun disconnect() {
            if (!writer && shared) LayerMemory.detach(id)
            remote = 0L
            sending = false
            pending = false
            main.removeCallbacks(retry)
            event("offline")
        }
        fun dispose() {
            if (remote != 0L) send(END)
            main.removeCallbacks(retry)
            if (shared) LayerMemory.detach(id)
            descriptor?.close()
        }
        fun changed(payload: ByteArray?) {
            if (!shared) latest = requireNotNull(payload).also { require(it.size == bytes + 32) }
            if (pending) merges++
            pending = true
            flush()
        }
        fun flush() {
            if (!pending || sending || remote == 0L) return
            val now = SystemClock.uptimeMillis()
            if (now < since + interval) {
                main.removeCallbacks(retry)
                main.postAtTime(retry, since + interval)
                return
            }
            since = now
            sending = true
            pending = false
            deliveries++
            if (Build.VERSION.SDK_INT >= 29 && Trace.isEnabled()) {
                Trace.setCounter("Layer.deliveries", deliveries)
            }
            send(DATA, latest)
        }

        fun receive(code: Int, b: Bundle, fd: ParcelFileDescriptor?) {
            val from = b.getLong("from")
            if (code == DISCOVER || code == OFFER) {
                if (b.getBoolean("write") == writer || b.getInt("display") != displayId) return
                if (b.getString("project") != project &&
                    (b.getString("project") != allowedProject || b.getString("accept") != project)) return
                if (b.getInt("size") != bytes || b.getInt("capacity") != capacity || b.getBoolean("shared") != shared) {
                    event("incompatible")
                    return
                }
                if (code == DISCOVER && !writer) {
                    send(DISCOVER)
                } else if (code == DISCOVER) {
                    remote = from
                    sending = false
                    send(OFFER)
                    event("online")
                    if (latest != null) { pending = true; flush() }
                } else if (!writer && b.getLong("to") == epoch) {
                    if (shared && (fd == null || LayerMemory.attach(id, fd.fd, bytes, capacity, from) < 0)) {
                        event("incompatible")
                        return
                    }
                    remote = from
                    event("online")
                    if (shared) send(WATCH)
                }
                return
            }
            if (from != remote || remote == 0L || b.getLong("to") != epoch) return
            when (code) {
                END -> disconnect()
                DATA -> if (!writer) {
                    val payload = b.getByteArray("payload")
                    if (shared || payload?.size == bytes + 32) event("record", payload)
                }
                ACK -> if (writer) { sending = false; flush() }
                WATCH -> if (writer && shared) event("watch", b.getBoolean("watch"))
            }
        }
    }

    init {
        channel.setMethodCallHandler { call, reply ->
            try {
                val name = call.argument<String>("name") ?: ""
                val slot by lazy { requireNotNull(slots[name]).also { require(it.id == call.argument<Number>("id")?.toLong()) } }
                when (call.method) {
                    "info" -> reply.success(info())
                    "open" -> {
                        require(name.length in 1..128 && name !in slots && slots.size < 32)
                        val size = requireNotNull(call.argument<Int>("bytes"))
                        val capacity = requireNotNull(call.argument<Int>("capacity"))
                        val writer = call.argument<String>("writer")
                        require(writer == "launcher" || writer == "wallpaper")
                        require(size in 1..4096 && capacity in 1..256 && size*capacity <= 262144)
                        val shared = call.argument<Boolean>("shared") == true && LayerMemory.available
                        val s = Slot(name, writer == role, size, capacity, shared, call.argument("peerProject"))
                        val hz = call.argument<Double>("notifyHz") ?: 0.0
                        require(hz.isFinite() && hz >= 0)
                        s.interval = if (hz > 0) kotlin.math.ceil(1000 / hz).toLong().coerceIn(1,60000) else 0L
                        if (s.writer && shared) {
                            val fd = LayerMemory.attach(s.id, -1, size, capacity, s.epoch)
                            if (fd < 0) {
                                reply.error("mapping_failed", name, null)
                                return@setMethodCallHandler
                            }
                            s.descriptor = ParcelFileDescriptor.adoptFd(fd)
                        }
                        slots[name] = s
                        reply.success(mapOf("id" to s.id, "epoch" to s.epoch, "writer" to s.writer, "shared" to shared))
                        s.send(DISCOVER)
                    }
                    "write" -> { require(slot.writer); slot.changed(call.argument("payload")); reply.success(null) }
                    "ack" -> { if (slot.remote == call.argument<Number>("remote")?.toLong()) slot.send(ACK); reply.success(null) }
                    "watch" -> {
                        slot.subscribed = call.argument<Boolean>("enabled") == true
                        if (Build.VERSION.SDK_INT >= 29 && Trace.isEnabled()) {
                            Trace.setCounter("Layer.readSeq", call.argument<Number>("sequence")?.toLong() ?: 0L)
                            Trace.setCounter("Layer.polling", if (slot.subscribed) 0L else 1L)
                        }
                        if (slot.remote != 0L) slot.send(WATCH)
                        reply.success(null)
                    }
                    "metrics" -> reply.success(mapOf("deliveries" to slot.deliveries, "merged" to slot.merges,
                        "inFlight" to slot.sending, "pending" to slot.pending, "connected" to (slot.remote != 0L)))
                    "close" -> { slot.dispose(); slots.remove(name); reply.success(null) }
                    else -> reply.notImplemented()
                }
            } catch (e: Exception) { reply.error("invalid_buffer", e.message, null) }
        }
    }

    @Suppress("DEPRECATION")
    fun receive(msg: Message) {
        val b = msg.data
        b.getParcelable<ParcelFileDescriptor>("fd").use { fd ->
            if (peer != null && msg.replyTo == peer) slots[b.getString("name")]?.receive(msg.what, b, fd)
        }
    }
    fun connect(target: Messenger?) {
        peer = target
        slots.values.forEach {
            it.disconnect()
            if (target != null) it.send(DISCOVER)
        }
    }
    fun reset() {
        slots.values.forEach { it.dispose() }
        slots.clear()
    }
    fun close() {
        reset()
        channel.setMethodCallHandler(null)
        peer = null
    }
}
