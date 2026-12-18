package dev.flutterlauncher.contract

import android.app.Service
import android.content.*
import android.os.*
import io.flutter.plugin.common.BinaryMessenger
import io.flutter.plugin.common.MethodChannel
import java.io.Closeable

/** Private to one APK. A group never starts the other Flutter engine. */
class LayerRouter : Service() {
    private data class Key(val group: String, val role: String, val display: Int) {
        fun peer() = Key(group, if (role == "launcher") "wallpaper" else "launcher", display)
    }
    private val clients = mutableMapOf<Key, Messenger>()
    private val deaths = mutableMapOf<Messenger, IBinder.DeathRecipient>()
    private fun unlink(client: Messenger) {
        deaths.remove(client)?.let { runCatching { client.binder.unlinkToDeath(it, 0) } }
    }
    private val main = Handler(Looper.getMainLooper())
    private fun send(client: Messenger?, code: Int, payload: ByteArray? = null, peer: Messenger? = null) {
        if (client == null) return
        try { client.send(Message.obtain(null, code).apply { replyTo = peer; data = Bundle().apply { putByteArray("payload", payload) } }) }
        catch (_: RemoteException) { }
    }
    private fun remove(key: Key, client: Messenger) {
        if (clients[key] == client) {
            unlink(client)
            clients.remove(key)
            send(clients[key.peer()], 3)
        }
    }
    private val router = Messenger(Handler(Looper.getMainLooper()) { msg ->
        val key = Key(msg.data.getString("group") ?: return@Handler true, msg.data.getString("role") ?: return@Handler true, msg.data.getInt("display"))
        val client = msg.replyTo ?: return@Handler true
        when (msg.what) {
            1 -> {
                if (clients[key] == client) return@Handler true
                try {
                    val death = IBinder.DeathRecipient { main.post { remove(key, client) } }
                    client.binder.linkToDeath(death, 0)
                    deaths[client] = death
                } catch (_: RemoteException) { return@Handler true }
                clients.put(key, client)?.let { previous ->
                    unlink(previous)
                    send(previous, 3)
                    send(clients[key.peer()], 3)
                }
                clients[key.peer()]?.let { send(it, 2, peer = client); send(client, 2, peer = it) }
            }
            3 -> remove(key, client)
            4 -> if (clients[key] == client) {
                val bytes = msg.data.getByteArray("payload")
                if (bytes != null && bytes.size <= 65536) send(clients[key.peer()], 4, bytes)
            }
        }
        true
    })
    override fun onDestroy() {
        clients.values.forEach(::unlink)
        clients.clear()
        super.onDestroy()
    }
    override fun onBind(intent: Intent): IBinder = router.binder
}

class LayerBridge(context: Context, messenger: BinaryMessenger, private val group: String,
                  private val role: String, private val project: String, private val surface: () -> Map<String, Any> = { emptyMap() }) : ServiceConnection, Closeable {
    private val app = context.applicationContext
    private val channel = MethodChannel(messenger, "dev.flutterlauncher/layers")
    private var broker: Messenger? = null
    private var online = false
    private var enabled = true
    private var closed = false
    private val buffers = LayerBuffers(context, messenger, role, project, surface)
    private val receiver = Messenger(Handler(Looper.getMainLooper()) { msg ->
        if (closed) return@Handler true
        if (msg.what in 10..19) {
            buffers.receive(msg)
        } else if (!enabled) return@Handler true
        else if (msg.what == 4) channel.invokeMethod("message", msg.data.getByteArray("payload"))
        else {
            online = msg.what == 2
            buffers.connect(if (online) msg.replyTo else null)
            channel.invokeMethod("connected", online)
        }
        true
    })
    init { buffers.receiver = receiver }
    fun resetBuffers() = buffers.reset()

    // Leave the router without disposing Dart's slots. Rejoining uses the
    // same discovery and shared-memory handshake as a new peer.
    fun setEnabled(value: Boolean) {
        if (closed || enabled == value) return
        enabled = value
        if (value) post(1) else {
            post(3)
            offline()
        }
    }

    private fun offline() {
        online = false
        buffers.connect(null)
        channel.invokeMethod("connected", false)
    }
    private fun post(code: Int, bytes: ByteArray? = null): Boolean {
        val service = broker ?: return false
        return try {
            service.send(Message.obtain(null, code).apply {
                replyTo = receiver
                data = Bundle().apply {
                    putInt("display", buffers.displayId)
                    putString("group", group)
                    putString("role", role)
                    putByteArray("payload", bytes)
                }
            })
            true
        } catch (_: RemoteException) { false }
    }
    private val bound = app.bindService(Intent(app, LayerRouter::class.java), this, Context.BIND_AUTO_CREATE)
    init {
        channel.setMethodCallHandler { call, result ->
            when (call.method) {
                "current" -> result.success(mapOf("target" to role, "project" to project, "connected" to online))
                "send" -> {
                    val bytes = call.arguments as? ByteArray
                    if (bytes == null || bytes.size > 65536) result.error("too_large", "64 KiB", null)
                    else result.success(online && post(4, bytes))
                }
                else -> result.notImplemented()
            }
        }
    }
    override fun onServiceConnected(name: ComponentName, service: IBinder) {
        if (closed) return
        broker = Messenger(service)
        if (enabled) post(1)
    }
    override fun onServiceDisconnected(name: ComponentName) {
        broker = null
        if (enabled) offline()
    }
    override fun close() {
        if (closed) return
        closed = true
        buffers.close()
        post(3)
        broker = null
        channel.setMethodCallHandler(null)
        if (bound) app.unbindService(this)
    }
}
