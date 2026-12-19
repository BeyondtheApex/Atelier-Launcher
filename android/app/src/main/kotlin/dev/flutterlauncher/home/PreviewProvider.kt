package dev.flutterlauncher.home

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.net.Uri
import android.os.Bundle
import org.json.JSONObject

/** Private management IPC. Each provider instance owns the debug listener for its slot. */
open class PreviewProvider : ContentProvider() {
    private val control by lazy { RunnerPreviewControl(requireNotNull(context), this is SecondPreviewProvider) }
    override fun onCreate() = true

    override fun call(method: String, arg: String?, extras: Bundle?): Bundle {
        val result = Bundle()
        try {
            val project = requireNotNull(arg)
            val request = JSONObject(extras?.getString("json") ?: "{}")
            val session = if (request.has("session")) request.getString("session") else null
            val closing = method == "debug.close"
            val owner = JitPreparationActivity.session
            if (owner != null && method in setOf("preview.current", "preview.frameStats", "preview.reload", "preview.reloadAssets", "preview.capture", "debug.connection", "debug.close")) {
                if (owner.project.id() != project || session != null && owner.sessionId != session) throw unavailable()
                if (owner.restartRequired && !closing) throw HostError("restart_required", "请重新打开预览")
                val reply = when (method) {
                    "preview.capture" -> ProjectWorkspace.exclusive(requireNotNull(context), project) {
                        val status = control.status(owner, request.getString("loadedRevision"))
                        val edge = request.optLong("maxEdge", 960L)
                        if (edge !in 128..1600) throw HostError("invalid_argument", "截图尺寸无效")
                        control.withVm { remote ->
                            RunnerFrame.receive(requireNotNull(context), remote, project, owner.sessionId, edge.toInt(), status, request.optString("layer", "auto"))
                        }
                    }
                    "preview.reload" -> control.reload(owner, request)
                    "preview.reloadAssets" -> control.reloadAssets(owner, request)
                    "debug.connection", "debug.close" -> JSONObject(runnerDebug.call(requireNotNull(context),
                        this is SecondPreviewProvider, project, owner.sessionId, closing))
                    else -> control.status(owner, if (method == "preview.frameStats") request.getString("loadedRevision") else null)
                }
                result.putString("result", reply.toString())
                return result
            }
            if (session == null || !(closing || method == "debug.connection")) throw unavailable()
            val reply = runnerDebug.call(requireNotNull(context), this is SecondPreviewProvider, project, session, closing)
            result.putString("result", JSONObject(reply).toString())
        } catch (error: HostError) {
            result.putString("error", error.code)
            result.putString("message", error.message?.take(65536))
            (error.details as? Map<*, *>)?.let { result.putString("details", JSONObject(it).toString()) }
        } catch (error: Exception) {
            result.putString("error", "preview_failure")
            result.putString("message", error.message)
        }
        return result
    }

    private fun unavailable() = HostError("preview_unavailable", "此项目的 JIT 预览尚未就绪或已结束")

    override fun query(uri: Uri, projection: Array<out String>?, selection: String?,
                       selectionArgs: Array<out String>?, sortOrder: String?): Cursor = throw UnsupportedOperationException()
    override fun insert(uri: Uri, values: ContentValues?): Uri = throw UnsupportedOperationException()
    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int =
        throw UnsupportedOperationException()
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = throw UnsupportedOperationException()
    override fun getType(uri: Uri): String? = null

    internal companion object {
        val runnerDebug = RunnerDebugSession()
        @JvmStatic fun invoke(context: Context, project: String, call: ProjectOperation): Any? {
            val sessions = PreviewLayers.list(context).filter { it.getString("project") == project &&
                it.getString("slot")!!.startsWith("jit") }
            val requested = call.argument<String>("session")
            val target = call.argument<String>("target")
            val group = call.argument<String>("previewId")
            val matching = sessions.filter { (requested == null || it.getString("session") == requested) &&
                (target == null || it.getString(PreviewLayers.ROLE) == target) &&
                (group == null || it.getString(PreviewLayers.GROUP) == group) }
            if (matching.isNotEmpty()) {
                if (call.method == "preview.current") {
                    val instances = matching.map { row ->
                        val result = invokeSlot(context, project, call, row.getString("slot") == "jit2") as Map<*, *>
                        result + mapOf("target" to row.getString(PreviewLayers.ROLE), "previewId" to row.getString(PreviewLayers.GROUP),
                            "visible" to row.getBoolean(PreviewLayers.SHOW))
                    }
                    return if (instances.size == 1) instances.single() + mapOf("instances" to instances)
                    else mapOf("instances" to instances)
                }
                if (matching.size != 1) throw HostError("invalid_argument", "Specify session")
                return invokeSlot(context, project, call, matching.single().getString("slot") == "jit2")
            }
            if (sessions.isNotEmpty() || target != null || group != null) throw HostError("preview_unavailable", "预览实例已结束")
            val task = PreviewTask.find(context, true, project) ?: throw HostError("preview_unavailable", "请先打开本项目的 JIT 预览")
            val slot = PreviewTask.slot(task)
            if (PreviewTask.pid(context, slot) == 0) throw HostError("preview_unavailable", "请先打开本项目的 JIT 预览")
            return invokeSlot(context, project, call, slot == "jit2")
        }

        fun invokeSlot(context: Context, project: String, call: ProjectOperation, second: Boolean): Any? {
            val payload = JSONObject(call.arguments).toString()
            if (payload.length > 64000) throw HostError("too_large", "重载参数过大")
            val uri = Uri.parse("content://dev.flutterlauncher.home." + if (second) "preview2" else "preview")
            val reply = context.contentResolver.call(uri, call.method, project, Bundle().apply { putString("json", payload) })
                ?: throw HostError("preview_unavailable", "预览进程已结束")
            reply.getString("error")?.let { code ->
                val details = reply.getString("details")?.let { HostOperations.value(JSONObject(it)) }
                throw HostError(code, reply.getString("message"), details)
            }
            return HostOperations.value(JSONObject(requireNotNull(reply.getString("result"))))
        }
    }
}
