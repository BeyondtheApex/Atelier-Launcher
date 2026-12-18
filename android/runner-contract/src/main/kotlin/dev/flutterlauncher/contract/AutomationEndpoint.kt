package dev.flutterlauncher.contract

import android.os.Binder
import android.os.Handler
import android.os.Looper
import io.flutter.plugin.common.BinaryMessenger
import io.flutter.plugin.common.MethodChannel
import io.flutter.plugin.common.JSONUtil
import org.json.JSONObject

/** Dedicated, host-to-renderer commands. Dart cannot nominate a project or a peer. */
class AutomationEndpoint(messenger: BinaryMessenger, private val hostUid: Int,
                         onReady: (AutomationEndpoint) -> Unit) : IRendererTool.Stub() {
    private val main = Handler(Looper.getMainLooper())
    private val channel = MethodChannel(messenger, "dev.flutterlauncher/automation")

    init {
        channel.setMethodCallHandler { call, result ->
            if (call.method == "ready") {
                result.success(null)
                onReady(this)
            } else result.notImplemented()
        }
    }

    override fun invoke(id: String, name: String, version: String, arguments: String, reply: IToolReply) {
        check(Binder.getCallingUid() == hostUid && name == "automation" && version == "1")
        main.post {
            fun complete(value: String?) { runCatching { reply.finish(value?.takeIf { it.length <= 64000 }) } }
            try {
                channel.invokeMethod("invoke", mapOf("id" to id, "arguments" to JSONUtil.unwrap(JSONObject(arguments))),
                    object : MethodChannel.Result {
                        override fun success(value: Any?) = complete(runCatching {
                            JSONObject().put("result", JSONObject.wrap(value)).toString()
                        }.getOrNull())
                        override fun error(code: String, message: String?, details: Any?) = complete(null)
                        override fun notImplemented() = complete(null)
                    })
            } catch (_: Exception) { complete(null) }
        }
    }
    override fun frame(request: String, output: android.os.ParcelFileDescriptor) {
        check(Binder.getCallingUid() == hostUid)
        main.post {
            fun fail(message: String) { runCatching { output.closeWithError(message) } }
            try {
                val args = JSONObject(request)
                channel.invokeMethod("frame", JSONUtil.unwrap(args), object : MethodChannel.Result {
                    override fun success(value: Any?) {
                        if (value !is ByteArray) return fail("no_pixels")
                        kotlin.concurrent.thread(isDaemon = true, name = "frame-pipe") {
                            runCatching { android.os.ParcelFileDescriptor.AutoCloseOutputStream(output).use { it.write(value) } }
                        }
                    }
                    override fun error(code: String, message: String?, details: Any?) = fail(message.orEmpty().take(180))
                    override fun notImplemented() = fail("frame_unsupported")
                })
            } catch (_: Exception) { fail("frame_failed") }
        }
    }

    override fun cancel(id: String) {
        check(Binder.getCallingUid() == hostUid)
        main.post { channel.invokeMethod("cancel", id) }
    }
}
