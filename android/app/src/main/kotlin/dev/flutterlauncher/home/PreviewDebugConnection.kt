package dev.flutterlauncher.home

import android.os.ParcelFileDescriptor
import dev.flutterlauncher.contract.DebugChannel
import dev.flutterlauncher.contract.IRunner
import dev.flutterlauncher.contract.IRunnerPreviewVm
import java.io.Closeable
import java.io.IOException
import java.io.InputStream
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

internal class DebugVm(val host: String, val connect: (String) -> DebugChannel) {
    companion object {
        fun runner(service: IRunnerPreviewVm, session: String): DebugVm {
            return DebugVm("localhost") { headers ->
                val (client, peer) = ParcelFileDescriptor.createSocketPair()
                try {
                    peer.use {
                        service.openWebSocket(IRunner.PROTOCOL_VERSION, session, headers, peer)
                    }
                    DebugChannel(client)
                } catch (e: Exception) {
                    client.close()
                    throw IOException("运行器调试连接失败", e)
                }
            }
        }
    }
}

/** The main APK owns the public listener, the displayed token and every accepted client. */
internal class PreviewDebugConnection(local: Boolean, port: Int, val publicPath: String, private val vm: DebugVm) : Closeable {
    private val listener = ServerSocket()
    private val io = Executors.newCachedThreadPool { r -> Thread(r, "preview-debug") }
    private val clients = mutableMapOf<Socket, DebugChannel?>()

    init {
        try {
            listener.reuseAddress = true
            listener.bind(InetSocketAddress(if (local) DEBUG_LOOPBACK else "0.0.0.0", port), 4)
            io.execute(::accept)
        } catch (e: IOException) {
            close()
            throw e
        }
    }

    fun port() = listener.localPort
    fun awaitClosed() = io.awaitTermination(1, TimeUnit.SECONDS)
    fun describe(session: String, host: String): Map<String, Any> {
        val port = port()
        return mapOf("session" to session, "uri" to "ws://${host}:${port}${publicPath}",
            "port" to port, "forward" to "adb forward tcp:${port} tcp:${port}")
    }

    private fun accept() {
        try {
            while (!listener.isClosed) {
                val client = listener.accept()
                synchronized(this) {
                    if (listener.isClosed || clients.size >= 4) client.close()
                    else {
                        clients[client] = null
                        io.execute { serve(client) }
                    }
                }
            }
        } catch (e: IOException) {
            if (!listener.isClosed) android.util.Log.w("PreviewDebug", "本机调试监听已结束", e)
        } finally { close() }
    }

    private fun serve(client: Socket) {
        try {
            client.soTimeout = 4000
            val input = client.getInputStream().buffered()
            val headers = handshake(input, client)
            if (headers == null) {
                client.getOutputStream().write("HTTP/1.1 404 Not Found\r\nConnection: close\r\nContent-Length: 0\r\n\r\n".toByteArray(Charsets.US_ASCII))
                return
            }
            vm.connect(headers).use { channel ->
                synchronized(this) {
                    if (listener.isClosed) return
                    clients[client] = channel
                    io.execute {
                        try { channel.input.copyTo(client.getOutputStream()) }
                        catch (_: IOException) { /* DevTools disconnected. */ }
                        finally { runCatching { client.close() } }
                    }
                }
                client.soTimeout = 0
                input.copyTo(channel.output)
            }
        } catch (_: IOException) { /* Session revocation also ends blocked reads. */ }
        finally {
            runCatching { client.close() }
            synchronized(this) { clients.remove(client) }
        }
    }

    private fun handshake(input: InputStream, client: Socket): String? {
        val header = ByteArray(8192)
        for (i in header.indices) {
            val byte = input.read()
            if (byte < 0) return null
            header[i] = byte.toByte()
            if (i < 3 || byte != 10 || header[i-1].toInt() != 13 || header[i-2].toInt() != 10 || header[i-3].toInt() != 13) continue
            val lines = String(header, 0, i - 3, Charsets.US_ASCII).split("\r\n")
            if (lines.first() != "GET ${publicPath} HTTP/1.1") return null
            val upstream = StringBuilder()
            var websocket = false
            for (line in lines.drop(1)) {
                val colon = line.indexOf(':')
                if (colon <= 0 || line.any { it == '\r' || it == '\n' || it == '\u0000' }) return null
                val name = line.substring(0, colon)
                val value = line.substring(colon + 1).trim()
                when {
                    name.equals("Upgrade", true) -> websocket = value.equals("websocket", true)
                    name.equals("Origin", true) && value == "http://${client.localAddress.hostAddress}:${client.localPort}" ->
                        upstream.append("Origin: http://").append(vm.host).append("\r\n")
                    name.equals("Origin", true) || name.startsWith("Sec-WebSocket-", true) -> upstream.append(line).append("\r\n")
                }
            }
            return upstream.toString().takeIf { websocket }
        }
        return null
    }

    @Synchronized override fun close() {
        runCatching { listener.close() }
        clients.forEach { (client, upstream) ->
            runCatching { client.close() }
            runCatching { upstream?.close() }
        }
        io.shutdown()
    }
}
