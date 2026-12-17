package dev.flutterlauncher.runner

import android.os.Binder
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import dev.flutterlauncher.contract.IPreviewQueries
import dev.flutterlauncher.contract.IRunner
import dev.flutterlauncher.contract.ISensorNotice
import io.flutter.plugin.common.BinaryMessenger
import io.flutter.plugin.common.EventChannel
import io.flutter.plugin.common.StandardMethodCodec
import org.json.JSONObject
import java.util.concurrent.FutureTask

/** Flutter channels are owned by the renderer. Only the host owns real or simulated sensor handles. */
internal class RunnerSensors(private val messenger: BinaryMessenger, queries: IPreviewQueries, private val hostUid: Int) {
    private val token = Binder()
    private val peer = queries.connectSensors(IRunner.PROTOCOL_VERSION, token)
    private val main = Handler(Looper.getMainLooper())
    private val channels = mutableMapOf<String, EventChannel>()
    private val legacy = EventChannel(messenger, "dev.flutterlauncher/sensors.accelerometer")
    private var legacyStream: Stream? = null
    private var generation = -1L
    @Volatile var accelerometerListening = false
        private set

    init {
        legacy.setStreamHandler(object : EventChannel.StreamHandler {
            override fun onListen(args: Any?, sink: EventChannel.EventSink) {
                onCancel(null)
                try {
                    val row = decode(peer.request("sensors.accelerometer", "{}")) as Map<*, *>
                    legacyStream = Stream(row["handle"] as String, true).also { it.onListen(args, sink) }
                } catch (e: Exception) { fail(sink, e) }
            }
            override fun onCancel(args: Any?) {
                legacyStream?.let {
                    it.onCancel(null)
                    runCatching { peer.request("sensors.unsubscribe", JSONObject().put("handle", it.handle).toString()) }
                }
                legacyStream = null
            }
        })
    }

    class Failure(val code: String, message: String?) : RuntimeException(message)
    private fun decode(reply: Bundle): Any? {
        reply.getString("error")?.let { throw Failure(it, reply.getString("message")) }
        val bytes = requireNotNull(reply.getByteArray("value"))
        require(bytes.size in 1..256 * 1024)
        return StandardMethodCodec.INSTANCE.decodeEnvelope(java.nio.ByteBuffer.wrap(bytes))
    }

    private fun fail(sink: EventChannel.EventSink, error: Exception) {
        sink.error((error as? Failure)?.code ?: "preview_unavailable", error.message, null)
        sink.endOfStream()
    }

    private inner class Stream(val handle: String, private val accelerometer: Boolean) : EventChannel.StreamHandler {
        private var active: ISensorNotice? = null
        override fun onListen(args: Any?, sink: EventChannel.EventSink) {
            onCancel(null)
            val notice = object : ISensorNotice.Stub() {
                private fun deliver(action: () -> Unit) {
                    if (Binder.getCallingUid() != hostUid) throw SecurityException("Unexpected sensor sender")
                    main.post { if (active === this) action() }
                }
                override fun state(state: String) = deliver {
                    if (!accelerometer) sink.success(mapOf("state" to state))
                    else if (state == "unavailable") sink.error("sensor_unavailable", state, null)
                }
                override fun sample(cursor: Long, timestamp: Long, accuracy: Int, values: DoubleArray) = deliver {
                    if (accelerometer) sink.success(listOf(timestamp, values[0], values[1], values[2]))
                    else sink.success(mapOf("cursor" to cursor, "timestampNs" to timestamp, "accuracy" to accuracy, "values" to values.toList()))
                    runCatching { peer.acknowledge(handle, this) }
                }
                override fun ended() = deliver {
                    active = null
                    if (accelerometer) accelerometerListening = false
                    sink.endOfStream()
                    remove(handle)
                }
            }
            active = notice
            try {
                decode(peer.listen(handle, true, notice))
                if (accelerometer) accelerometerListening = true
            } catch (e: Exception) { active = null; fail(sink, e) }
        }
        override fun onCancel(args: Any?) {
            val old = active ?: return
            active = null
            if (accelerometer) accelerometerListening = false
            runCatching { peer.listen(handle, false, old) }
        }
    }

    // The method channel uses a background task queue. Install the named event channel before returning its handle.
    fun request(operation: String, args: Map<*, *>): Any? {
        val reply = peer.request(operation, JSONObject(args).toString())
        val value = decode(reply)
        if (operation in setOf("sensors.subscribe", "sensors.unsubscribe")) {
            val task = FutureTask {
                if (operation == "sensors.subscribe") {
                    val current = reply.getLong("generation")
                    if (generation != current) {
                        channels.keys.toList().forEach(::remove)
                        generation = current
                    }
                    val id = (value as Map<*, *>)["handle"] as String
                    val channel = EventChannel(messenger, "dev.flutterlauncher/sensors/$id")
                    channels[id] = channel
                    channel.setStreamHandler(Stream(id, false))
                } else remove(args["handle"] as String)
            }
            main.post(task)
            task.get()
        }
        return value
    }

    private fun remove(handle: String) { channels.remove(handle)?.setStreamHandler(null) }
    fun resumed(value: Boolean) { runCatching { peer.resumed(value) } }
    fun close() {
        legacy.setStreamHandler(null)
        channels.keys.toList().forEach(::remove)
        resumed(false)
    }
}
