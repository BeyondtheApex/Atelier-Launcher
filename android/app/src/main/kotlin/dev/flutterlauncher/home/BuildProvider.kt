package dev.flutterlauncher.home

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.net.Uri
import android.os.Bundle
import org.json.JSONObject

/** Private management IPC for build jobs and cancellation. */
class BuildProvider : ContentProvider() {
    override fun call(operation: String, project: String?, args: Bundle?): Bundle {
        val reply = Bundle()
        try {
            if (project == null) throw HostError("invalid_argument", "缺少构建项目")
            val jobs = BuildJobs.get(requireNotNull(context))
            val fields = jsonValue(JSONObject(requireNotNull(args?.getString("json")))) as Map<*, *>
            val call = ProjectOperation(operation, fields)
            val result = when (operation) {
                "build.start" -> jobs.start(project, call)
                "build.status" -> jobs.status(project, call.argument("task"))
                "build.events" -> jobs.events(project, call)
                "build.cancel" -> jobs.cancel(project, call.argument("task"))
                else -> throw HostError("unsupported", "未知构建操作")
            }
            reply.putString("json", JSONObject(result).toString())
        } catch (failure: Exception) {
            reply.putString("error", if (HostError.storageFull(failure)) "storage_full" else (failure as? HostError)?.code ?: "build_failed")
            reply.putString("message", failure.message)
        }
        return reply
    }

    override fun onCreate() = true
    override fun getType(uri: Uri): String? = null
    override fun query(uri: Uri, projection: Array<out String>?, selection: String?, args: Array<out String>?, sort: String?): Cursor = throw UnsupportedOperationException()
    override fun insert(uri: Uri, values: ContentValues?): Uri = throw UnsupportedOperationException()
    override fun update(uri: Uri, values: ContentValues?, selection: String?, args: Array<out String>?): Int = throw UnsupportedOperationException()
    override fun delete(uri: Uri, selection: String?, args: Array<out String>?): Int = throw UnsupportedOperationException()

    companion object {
        private val URI = Uri.parse("content://dev.flutterlauncher.home.builds")

        @JvmStatic fun invoke(context: Context, project: String, call: ProjectOperation): Any? {
            val args = Bundle().apply { putString("json", JSONObject(call.arguments).toString()) }
            val reply = context.contentResolver.call(URI, call.method, project, args)
                ?: throw HostError("unavailable", "构建服务没有响应")
            reply.getString("error")?.let { throw HostError(it, reply.getString("message")) }
            return jsonValue(JSONObject(reply.getString("json")))
        }
    }
}
