package dev.flutterlauncher.home

import android.app.Activity
import android.content.ContentValues
import android.util.Log
import io.flutter.plugin.common.MethodCall
import io.flutter.plugin.common.MethodChannel
import org.json.JSONObject
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import java.util.function.BooleanSupplier

/** Reserve the request before dispatch. Only a system callback can confirm the outcome. */
internal class SystemEffects(private val activity: Activity, private val project: String, private val profile: String,
                            private val active: BooleanSupplier) {
    interface Receipt : MethodChannel.Result {
        fun requestId(): String? = null
    }

    private data class Prior(val outcome: String, val empty: Boolean, val audit: String)

    fun restore(request: String?, operation: String): MethodChannel.Result? =
        request?.let { receipt(arrayOf(project, profile, it), operation, null) }

    fun submit(supplied: String?, call: MethodCall, response: MethodChannel.Result, dispatch: ShellGateway.DesktopCalls) {
        if (supplied != null && !REQUEST.matches(supplied)) throw HostError("invalid_argument", "请求 ID 需为 1 至 128 个字母、数字或 ._:-")
        val request = supplied ?: UUID.randomUUID().toString()
        val key = arrayOf(project, profile, request)
        AccessJournal.enqueue {
            try {
                val store = AccessJournal.writer(activity)
                val db = store.writableDatabase
                val fingerprint = WorkspaceFiles.revision(canonical(call.arguments ?: emptyMap<String, Any>()).toByteArray())
                val prior: Prior?
                db.beginTransactionNonExclusive()
                try {
                    prior = db.query("effect_requests", arrayOf("operation", "fingerprint", "outcome", "empty_reply", "audit_state"),
                        MATCH, key, null, null, null).use {
                        if (!it.moveToFirst()) return@use null
                        if (it.getString(0) != call.method || it.getString(1) != fingerprint)
                            throw HostError("request_conflict", "此请求 ID 已用于不同的操作或参数")
                        Prior(it.getString(2), it.getInt(3) != 0, it.getString(4))
                    }
                    if (prior == null) db.insertOrThrow("effect_requests", null, ContentValues().apply {
                        put("project", project)
                        put("profile", profile)
                        put("request", request)
                        put("operation", call.method)
                        put("fingerprint", fingerprint)
                        put("time", System.currentTimeMillis())
                        put("automatic", if (supplied == null) 1 else 0)
                    })
                    db.setTransactionSuccessful()
                } finally { db.endTransaction() }
                if (prior != null) {
                    val audit = if (prior.audit == "failed" || prior.audit == "pending" && prior.outcome != "unconfirmed")
                        completeAudit(store, key, call.method, prior.outcome) else prior.audit
                    deliver { replay(response, request, prior, audit) }
                } else {
                    val receiver = receipt(key, call.method, response)
                    activity.runOnUiThread {
                        if (!active.asBoolean) receiver.error("not_started", "窗口已关闭", null)
                        else try { dispatch.handle(call, receiver) } catch (error: RuntimeException) { ShellGateway.fail(receiver, error) }
                    }
                }
            } catch (failure: Exception) { deliver { ShellGateway.fail(response, failure) } }
        }
    }

    private fun replay(reply: MethodChannel.Result, request: String, prior: Prior, audit: String) {
        val detail = mapOf("requestId" to request, "outcome" to prior.outcome, "auditState" to audit)
        when (prior.outcome) {
            "ok" -> if (prior.empty) reply.success(null) else reply.error("already_completed", "原请求已完成，可在管理页查看记录", detail)
            "unconfirmed" -> reply.error("effect_unconfirmed", "已提交过此请求，系统结果尚未确认", detail)
            else -> reply.error(prior.outcome, "此请求已有执行结果", detail)
        }
    }

    private fun receipt(key: Array<String>, operation: String, target: MethodChannel.Result?) = object : Receipt {
        private val done = AtomicBoolean()
        override fun requestId() = key[2]
        private fun finish(outcome: String, empty: Boolean, send: (MethodChannel.Result) -> Unit) {
            if (!done.compareAndSet(false, true)) return
            AccessJournal.enqueue {
                try {
                    val store = AccessJournal.writer(activity)
                    val db = store.writableDatabase
                    val fields = ContentValues().apply { put("outcome", outcome); put("time", System.currentTimeMillis()); put("empty_reply", empty) }
                    if (db.update("effect_requests", fields, "$MATCH AND operation=? AND audit_state='pending' AND outcome='unconfirmed'",
                            key + operation) != 0) {
                        completeAudit(store, key, operation, outcome)
                        db.execSQL("DELETE FROM effect_requests WHERE project=? AND automatic=1 AND audit_state='written' " +
                            "AND time<(SELECT time FROM effect_requests WHERE project=? AND automatic=1 ORDER BY time DESC LIMIT 1 OFFSET 512)",
                            arrayOf(project, project))
                    }
                } catch (failed: RuntimeException) { Log.e("LauncherAccess", "无法保存系统操作结果", failed) }
                finally { if (target != null) deliver { send(target) } }
            }
        }
        override fun success(result: Any?) = finish("ok", result == null) { it.success(result) }
        override fun error(code: String, message: String?, details: Any?) =
            finish(if (code == "effect_unconfirmed") "unconfirmed" else code, false) { it.error(code, message, details) }
        override fun notImplemented() = finish("unsupported", false) { it.notImplemented() }
    }

    private fun deliver(send: Runnable) = activity.runOnUiThread { if (active.asBoolean) send.run() }

    fun audit(operation: String, outcome: String, send: Runnable?) = AccessJournal.record(activity, project, profile, operation, outcome,
        send?.let { Runnable { deliver(it) } })

    private fun completeAudit(store: AccessStore, key: Array<String>, operation: String, outcome: String): String {
        val db = store.writableDatabase
        db.beginTransactionNonExclusive()
        try {
            val written = db.query("effect_requests", arrayOf("audit_state"), MATCH, key, null, null, null).use {
                check(it.moveToFirst()) { "缺少系统操作记录" }
                it.getString(0) == "written"
            }
            if (!written) {
                store.record(key[0], operation, outcome, key[2])
                db.update("effect_requests", ContentValues().apply { put("audit_state", "written") }, MATCH, key)
            }
            db.setTransactionSuccessful()
            return "written"
        } catch (error: RuntimeException) { Log.e("LauncherAccess", "无法写入系统操作审计", error) }
        finally { db.endTransaction() }
        db.update("effect_requests", ContentValues().apply { put("audit_state", "failed") }, "$MATCH AND audit_state!='written'", key)
        return "failed"
    }

    companion object {
        private const val MATCH = "project=? AND profile=? AND request=?"
        private val REQUEST = Regex("[a-zA-Z0-9_.:-]{1,128}")

        @JvmStatic fun windowClosed(result: MethodChannel.Result?) {
            if (result is Receipt) result.error("effect_unconfirmed", "原窗口已关闭，系统结果尚未确认", null)
        }

        private fun canonical(value: Any?): String = when (value) {
            is Map<*, *> -> value.entries.sortedBy { it.key as String }.joinToString(",", "{", "}") {
                JSONObject.quote(it.key as String) + "=" + canonical(it.value)
            }
            is List<*> -> value.joinToString(",", "[", "]", transform = ::canonical)
            is String -> JSONObject.quote(value)
            else -> value.toString()
        }
    }
}
