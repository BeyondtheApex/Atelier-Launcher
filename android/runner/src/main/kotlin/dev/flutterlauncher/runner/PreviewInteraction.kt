package dev.flutterlauncher.runner

import android.app.Activity
import android.app.ActivityOptions
import android.app.PendingIntent
import android.content.Intent
import android.os.Build
import android.os.Handler
import android.os.Looper
import dev.flutterlauncher.contract.RunnerPeer
import io.flutter.plugin.common.JSONUtil
import io.flutter.plugin.common.MethodChannel
import org.json.JSONArray

/** The current renderer Activity presents a one-use host intent. Only SDK results return to Dart. */
internal class PreviewInteraction {
    var window: Activity? = null
    private val main = Handler(Looper.getMainLooper())
    private var reply: MethodChannel.Result? = null

    fun launch(intent: PendingIntent, result: MethodChannel.Result) {
        main.post {
            val activity = window
            if (intent.creatorPackage != RunnerPeer.HOME || activity == null || activity.isFinishing || !activity.hasWindowFocus()) {
                result.error("foreground_required", "请在前台预览窗口操作", null)
                return@post
            }
            if (reply != null) {
                result.error("busy", "已有系统请求待处理", null)
                return@post
            }
            reply = result
            try {
                val options = ActivityOptions.makeBasic()
                if (Build.VERSION.SDK_INT >= 34) options.pendingIntentBackgroundActivityStartMode =
                    ActivityOptions.MODE_BACKGROUND_ACTIVITY_START_ALLOWED
                activity.startIntentSenderForResult(intent.intentSender, REQUEST, null, 0, 0, 0, options.toBundle())
            } catch (_: Exception) {
                finish("preview_unavailable", "系统请求已失效")
            }
        }
    }

    fun result(code: Int, data: Intent?) {
        val sink = reply ?: return
        reply = null
        val error = data?.getStringExtra("error")
        val value = data?.getStringExtra("value")
        when {
            code != Activity.RESULT_OK -> sink.error("cancelled", "系统请求已取消", null)
            error != null -> sink.error(error, data.getStringExtra("message"), null)
            value == null -> sink.error("preview_unavailable", "系统请求已失效", null)
            else -> sink.success(JSONUtil.unwrap(JSONArray(value).get(0)))
        }
    }

    fun finish(code: String, message: String) {
        reply?.error(code, message, null)
        reply = null
    }

    companion object { const val REQUEST = 8143 }
}
