package dev.flutterlauncher.home

import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.net.Uri
import android.os.Bundle
import org.json.JSONObject

/** The management process initializes the model runtime on the first model request. */
class ModelProvider : ContentProvider() {
    private val broker by lazy { ModelBroker(requireNotNull(context).applicationContext) }

    override fun onCreate() = true

    override fun call(method: String, arg: String?, extras: Bundle?): Bundle {
        val reply = Bundle()
        try {
            // Only host processes may submit management flags and model grants.
            if (android.os.Binder.getCallingUid() != android.os.Process.myUid())
                throw HostError("invalid_scope", "仅允许主应用访问模型服务")
            val scope = requireNotNull(extras)
            val payload = scope.getString("json", "{}")
            if (payload.length > 160000) throw HostError("too_large", getString(R.string.model_payload_large))
            val input = JSONObject(payload)
            if (method == "capture.layers") {
                val project = requireNotNull(arg)
                val session = scope.getString("session") ?: throw IllegalArgumentException()
                val selection = CaptureLayers.resolve(requireNotNull(context), project, session,
                    input.optString("layer", "auto"), false, scope.getBoolean("desktop"))
                reply.putString("layer", selection.layer)
                reply.putInt("x", selection.x)
                reply.putInt("y", selection.y)
                reply.putBinder("front", DartAgentTools.renderer(project, selection.front).asBinder())
                selection.back?.let { reply.putBinder("back", DartAgentTools.renderer(project, it).asBinder()) }
                return reply
            }
            val value = when {
                scope.containsKey("peer") && method in peerOperations ->
                    DartAgentTools.bind(requireNotNull(context).applicationContext, arg, scope.getString("engine"), scope.getBinder("peer"), scope.getInt("peerUid", -1), method, input)
                method.startsWith("agent.") -> {
                    val declarations = scope.getStringArrayList("declarations") ?: throw HostError("invalid_scope", getString(R.string.model_missing_scope))
                    AgentBroker.get(context).call(arg, declarations, method, input, scope.getString("runtime", ""),
                        scope.getString("desktopProfile"), scope.getBoolean("nativePanel", false))
                }
                else -> broker.call(arg, method, input)
            }
            reply.putString("json", value.toString())
        } catch (failure: HostError) {
            reply.putString("error", failure.code)
            reply.putString("message", failure.message)
        } catch (failure: Exception) {
            if (failure is java.io.IOException && (method == "agent.importArchive" || method == "agent.exportArchive")) {
                reply.putString("error", "archive_io")
                val message = if (method == "agent.importArchive") R.string.archive_read else R.string.archive_write
                reply.putString("message", getString(message) + ": " + (failure.localizedMessage ?: failure.javaClass.simpleName))
            } else {
                // Exception messages can contain model inputs or document names. Keep only the call sites.
                android.util.Log.w("ModelProvider", failure.javaClass.name + "\n" + failure.stackTrace.take(16).joinToString("\n"))
                reply.putString("error", "invalid_request")
                reply.putString("message", getString(R.string.model_invalid_request))
            }
        }
        return reply
    }

    private fun getString(id: Int) = requireNotNull(context).getString(id)
    override fun getType(uri: Uri): String? = null
    override fun query(uri: Uri, projection: Array<out String>?, selection: String?, selectionArgs: Array<out String>?, sortOrder: String?): Cursor = throw UnsupportedOperationException()
    override fun insert(uri: Uri, values: ContentValues?): Uri = throw UnsupportedOperationException()
    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int = throw UnsupportedOperationException()
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = throw UnsupportedOperationException()

    companion object {
        @JvmField internal val URI: Uri = Uri.parse("content://dev.flutterlauncher.home.models")
        private val peerOperations = setOf("automation.attach", "agent.registerTool", "agent.unregisterTool", "disconnect")
    }
}
