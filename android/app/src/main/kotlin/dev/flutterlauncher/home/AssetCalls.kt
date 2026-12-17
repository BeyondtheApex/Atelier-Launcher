package dev.flutterlauncher.home

import android.app.Activity
import android.content.Intent
import io.flutter.plugin.common.MethodCall
import io.flutter.plugin.common.MethodChannel
import java.util.concurrent.Callable

internal class AssetCalls(private val activity: Activity, profile: String, project: String, private val background: Background) {
    fun interface Background {
        fun run(result: MethodChannel.Result, work: Callable<*>)
    }

    private val assets = UserAssets(activity, profile)
    private val usage = StorageUsage(activity, profile, project)
    private data class Pick(val result: MethodChannel.Result, val instance: String)
    private var pending: Pick? = null

    fun handle(call: MethodCall, result: MethodChannel.Result): Boolean {
        when (call.method) {
            "assets.import" -> {
                if (pending != null) throw HostError("busy", "已有资产选择窗口")
                if (!activity.hasWindowFocus()) throw HostError("foreground_required", "请在前台选择文件")
                val scope = StorageCalls.instance(call)
                activity.startActivityForResult(picker(call), PICK)
                pending = Pick(result, scope)
            }
            "assets.list", "assets.open", "assets.remove" -> background.run(result) { query(assets, call) }
            "storage.usage" -> background.run(result) { usage.inspect(StorageCalls.instance(call)) }
            "storage.clearCache" -> background.run(result) { usage.clear() }
            else -> return false
        }
        return true
    }

    fun activityResult(request: Int, code: Int, data: Intent?): Boolean {
        if (request != PICK) return false
        val pick = pending ?: return false
        pending = null
        val uri = data?.data
        if (code == Activity.RESULT_OK && uri != null)
            background.run(pick.result) { assets.importFile(pick.instance, uri) }
        else pick.result.error("cancelled", "已取消资产导入", null)
        return true
    }

    fun close() {
        SystemEffects.windowClosed(pending?.result)
        pending = null
    }

    companion object {
        private const val PICK = 7764
        private val MIME = Regex("[A-Za-z0-9.+*_-]+/[A-Za-z0-9.+*_-]+")
        fun picker(call: MethodCall): Intent {
            val mime = call.argument<String>("mime") ?: "*/*"
            if (!MIME.matches(mime)) throw HostError("invalid_argument", "文件类型无效")
            return Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType(mime)
        }
        fun query(assets: UserAssets, call: MethodCall): Any? {
            val instance = StorageCalls.instance(call)
            return when (call.method) {
                "assets.list" -> assets.list(instance, call.argument("after"), number(call, "limit", 64, 256).toInt())
                "assets.open" -> assets.open(instance, call.argument("id"), number(call, "offset", 0, Long.MAX_VALUE),
                    number(call, "limit", 65536, 1048576).toInt())
                "assets.remove" -> { assets.remove(instance, call.argument("id")); null }
                else -> throw HostError("unsupported", "未知资产操作")
            }
        }
        fun number(call: MethodCall, key: String, fallback: Long, max: Long): Long {
            val value = call.argument<Number>(key)?.toLong() ?: return fallback
            if (value !in 0..max) throw HostError("invalid_argument", "读取范围无效")
            return value
        }
    }
}
