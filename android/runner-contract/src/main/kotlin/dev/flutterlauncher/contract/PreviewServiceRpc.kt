package dev.flutterlauncher.contract

import android.net.LocalSocket
import android.net.LocalSocketAddress
import android.net.Uri
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.URL

/** Transport for the three internal reload RPCs. The caller supplies its own session socket. */
object PreviewServiceRpc {
    private const val MAX_REPLY = 4 * 1024 * 1024

    fun request(address: String, socket: File?, method: String, isolate: String?, delta: File?): JSONObject {
        require(method in setOf("getVM", "reloadSources", "ext.flutter.reassemble"))
        val base = Uri.parse(address)
        val response = if (socket != null) {
            if (base.scheme != "unix" || base.path != socket.absolutePath) throw IOException("预览调试服务套接字不匹配")
            val token = base.getQueryParameter("token")
            if (token.isNullOrEmpty()) throw IOException("预览调试服务缺少会话令牌")
            val target = Uri.Builder().appendPath(token).appendPath(method)
            // The relative builder does not add a leading slash without an authority.
            val path = "/" + parameters(target, isolate, delta).toString().trimStart('/')
            LocalSocket().use { client ->
                client.connect(LocalSocketAddress(socket.absolutePath, LocalSocketAddress.Namespace.FILESYSTEM))
                client.soTimeout = 30000
                client.outputStream.write("GET $path HTTP/1.0\r\nHost: localhost\r\nConnection: close\r\n\r\n".toByteArray(Charsets.US_ASCII))
                val message = read(client.inputStream)
                val headerEnd = message.indexOf("\r\n\r\n")
                if (headerEnd !in 0..16384 || message.substringBefore("\r\n").split(' ').getOrNull(1) != "200")
                    throw IOException("预览调试服务 HTTP 响应无效")
                message.substring(headerEnd + 4)
            }
        } else {
            if (base.scheme != "http" || base.host == null || !InetAddress.getByName(base.host).isLoopbackAddress)
                throw IOException("无效的预览调试服务地址")
            val uri = parameters(base.buildUpon().appendPath(method), isolate, delta)
            val connection = URL(uri.toString()).openConnection() as HttpURLConnection
            try {
                connection.instanceFollowRedirects = false
                connection.connectTimeout = 3000
                connection.readTimeout = 30000
                connection.inputStream.use(::read)
            } finally { connection.disconnect() }
        }
        val reply = JSONObject(response)
        if (reply.has("error")) throw IOException(reply.getJSONObject("error").toString())
        return reply.getJSONObject("result")
    }

    private fun parameters(url: Uri.Builder, isolate: String?, delta: File?): Uri {
        if (isolate != null) url.appendQueryParameter("isolateId", isolate)
        if (delta != null) url.appendQueryParameter("rootLibUri", Uri.fromFile(delta).toString())
        return url.build()
    }

    private fun read(input: InputStream): String {
        val out = ByteArrayOutputStream()
        val buffer = ByteArray(8192)
        while (true) {
            val n = input.read(buffer)
            if (n < 0) break
            if (n > MAX_REPLY - out.size()) throw IOException("预览调试服务响应过大")
            out.write(buffer, 0, n)
        }
        return out.toString("UTF-8")
    }
}
