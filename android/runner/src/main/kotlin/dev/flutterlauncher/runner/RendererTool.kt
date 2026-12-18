package dev.flutterlauncher.runner

import android.os.Binder
import android.os.Handler
import android.os.Looper
import dev.flutterlauncher.contract.IRendererTool
import dev.flutterlauncher.contract.IToolReply
import io.flutter.plugin.common.BinaryMessenger
import io.flutter.plugin.common.JSONUtil
import io.flutter.plugin.common.MethodChannel
import org.json.JSONObject

internal class RendererTool(messenger: BinaryMessenger, private val hostUid: Int) : IRendererTool.Stub() {
    private val main = Handler(Looper.getMainLooper())
    private val channel = MethodChannel(messenger, "dev.flutterlauncher/provided-tools")

    override fun invoke(id: String, name: String, version: String, arguments: String, reply: IToolReply) {
        check(Binder.getCallingUid() == hostUid)
        main.post {
            fun complete(json: String?) { runCatching { reply.finish(json?.takeIf { it.length <= 64000 }) } }
            try {
                require(arguments.length <= 64000)
                val payload = mapOf("id" to id, "name" to name, "version" to version,
                    "arguments" to JSONUtil.unwrap(JSONObject(arguments)))
                channel.invokeMethod("invoke", payload, object : MethodChannel.Result {
                    override fun success(value: Any?) {
                        complete(runCatching { JSONObject().put("result", JSONObject.wrap(value) ?: JSONObject.NULL).toString() }.getOrNull())
                    }
                    override fun error(code: String, message: String?, details: Any?) = complete(null)
                    override fun notImplemented() = complete(null)
                })
            } catch (_: Exception) { complete(null) }
        }
    }

    override fun frame(request: String, output: android.os.ParcelFileDescriptor) = output.close()
    override fun cancel(id: String) {
        check(Binder.getCallingUid() == hostUid)
        main.post { channel.invokeMethod("cancel", id) }
    }
}
