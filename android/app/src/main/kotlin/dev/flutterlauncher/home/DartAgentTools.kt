package dev.flutterlauncher.home

import android.content.Context
import android.os.*
import dev.flutterlauncher.contract.IRendererTool
import dev.flutterlauncher.contract.IToolReply
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.*
import java.util.function.BooleanSupplier

/** Management-process registry. Engine identity comes from its Binder endpoint. */
internal object DartAgentTools {
    const val INVOKE = DYNAMIC_TOOL
    private data class Provider(val project: String, val engine: String, val peer: IRendererTool, val uid: Int, val descriptor: JSONObject)
    private data class Engine(val project: String, val peer: IBinder, val death: IBinder.DeathRecipient)
    private data class Pending(val tool: String, val result: CompletableFuture<JSONObject>)
    private val engines = mutableMapOf<String, Engine>()
    private val providers = linkedMapOf<String, Provider>()
    private val pending = mutableMapOf<String, Pending>()
    private val lock = Any()
    private fun error(context: Context, code: String, label: Int) = HostError(code, context.getString(label))

    @JvmStatic fun provided(name: String) = name.startsWith("dart:")

    fun bind(context: Context, project: String?, engine: String?, binder: IBinder?, uid: Int, operation: String, args: JSONObject): JSONObject = synchronized(lock) {
        if (uid < 0 || project == null || engine == null || !engine.matches(Regex("[a-f0-9-]{36}")) || binder == null)
            throw error(context, "invalid_scope", R.string.studio_tool_identity)
        val owner = engines[engine]
        if (owner != null && (owner.project != project || owner.peer != binder)) throw error(context, "invalid_scope", R.string.studio_tool_owner)
        if (operation == "disconnect") {
            disconnect(context, engine, binder)
            return@synchronized JSONObject()
        }
        val name = args.getString("name")
        if (!name.matches(Regex("[a-zA-Z][a-zA-Z0-9_]{0,47}"))) throw error(context, "invalid_argument", R.string.studio_tool_name)
        val automation = operation == "automation.attach"
        val id = if (automation) "ui:$project:$engine" else "dart:$project:$engine:$name"
        if (operation == "agent.unregisterTool") drop(context, id) else {
            val old = providers[id]
            val version = args.getString("version")
            val parameters = args.getJSONObject("parameters")
            val returns = args.getJSONObject("returns")
            if (args.toString().length > 16000 || version.isBlank() || parameters.optString("type") != "object" || !returns.has("type"))
                throw error(context, "invalid_argument", R.string.studio_tool_schema)
            if (old?.descriptor?.optString("version") == version &&
                (old.descriptor.getJSONObject("parameters").toString() != parameters.toString() || old.descriptor.getJSONObject("returns").toString() != returns.toString()))
                throw error(context, "request_conflict", R.string.studio_tool_version)
            if (old == null && providers.size >= 128) throw error(context, "busy", R.string.studio_tool_capacity)
            val descriptor = JSONObject().put("id", id).put("name", name).put("project", project).put("provider", engine)
                .put("version", version).put("description", args.optString("description"))
                .apply {
                    if (automation) put("mode", args.getString("mode")).put("target", args.getString("target"))
                        .put("display", args.optInt("display")).put("enabled", args.optBoolean("enabled", true))
                        .put("x", args.optInt("x")).put("y", args.optInt("y"))
                    else if (args.has("session")) put("session", args.getString("session"))
                }.put("parameters", parameters).put("returns", returns)
            if (owner == null) {
                val death = IBinder.DeathRecipient { disconnect(context, engine, binder) }
                binder.linkToDeath(death, 0)
                engines[engine] = Engine(project, binder, death)
            }
            if (old != null && old.descriptor.getString("version") != version) {
                pending.values.filter { it.tool == id }.forEach {
                    it.result.completeExceptionally(error(context, "tool_changed", R.string.studio_tool_changed))
                }
            }
            providers[id] = Provider(project, engine, IRendererTool.Stub.asInterface(binder), uid, descriptor)
        }
        JSONObject().put("id", id)
    }

    private fun disconnect(context: Context, engine: String, peer: IBinder) = synchronized(lock) {
        if (engines[engine]?.peer == peer) providers.filterValues { it.engine == engine }.keys.toList().forEach { drop(context, it) }
    }

    private fun drop(context: Context, id: String) {
        val removed = providers.remove(id) ?: return
        if (providers.values.none { it.engine == removed.engine }) engines.remove(removed.engine)?.let { it.peer.unlinkToDeath(it.death, 0) }
        pending.values.filter { it.tool == id }.forEach { it.result.completeExceptionally(error(context, "tool_offline", R.string.agent_offline)) }
    }

    @JvmStatic fun catalog(project: String?): JSONArray = synchronized(lock) {
        JSONArray(providers.values.filter { provided(it.descriptor.getString("id")) && (project == null || it.project == project) }.map { it.descriptor })
    }
    @JvmStatic fun descriptor(id: String): JSONObject? = synchronized(lock) { if (provided(id)) providers[id]?.descriptor else null }

    fun targets(project: String): List<JSONObject> = synchronized(lock) {
        providers.values.filter { it.project == project && it.descriptor.getString("id").startsWith("ui:") }.map { it.descriptor }
    }

    @JvmStatic fun invoke(context: Context, project: String, id: String, version: String, args: JSONObject, callId: String, cancelled: BooleanSupplier): JSONObject {
        if (!provided(id)) throw error(context, "undeclared", R.string.studio_tool_scope)
        return request(context, project, id, version, args, callId, cancelled, 90000)
    }

    fun renderer(project: String, engine: String): IRendererTool =
        synchronized(lock) { providers["ui:$project:$engine"]?.peer }
            ?: throw HostError("preview_unavailable", "Target closed")

    fun frame(peer: IRendererTool, request: JSONObject): ParcelFileDescriptor {
        val pipe = ParcelFileDescriptor.createReliablePipe()
        try {
            peer.frame(request.toString(), pipe[1])
            if (peer.asBinder() !is Binder) pipe[1].close()
            return pipe[0]
        } catch (e: Exception) {
            pipe.forEach { it.close() }
            throw e
        }
    }

    fun control(context: Context, project: String, engine: String, args: JSONObject, cancelled: BooleanSupplier) =
        request(context, project, "ui:$project:$engine", "1", args, java.util.UUID.randomUUID().toString(), cancelled, 20000)

    private fun request(context: Context, project: String, id: String, version: String, args: JSONObject,
                        callId: String, cancelled: BooleanSupplier, timeout: Long): JSONObject {
        if (cancelled.asBoolean) throw error(context, "cancelled", R.string.studio_tool_cancelled)
        val future = CompletableFuture<JSONObject>()
        val provider = synchronized(lock) {
            val p = providers[id] ?: throw error(context, "tool_offline", R.string.agent_offline)
            if (p.project != project) throw error(context, "undeclared", R.string.studio_tool_scope)
            if (version != p.descriptor.getString("version")) throw error(context, "tool_changed", R.string.studio_tool_changed)
            if (args.toString().length > 64000) throw error(context, "too_large", R.string.studio_tool_arguments)
            OperationSchema.arguments(schema(p), HostOperations.value(args))
            if (callId in pending) throw error(context, "request_conflict", R.string.studio_tool_duplicate)
            pending[callId] = Pending(id, future)
            p
        }
        try {
            val reply = object : IToolReply.Stub() {
                override fun finish(json: String?) {
                    if (Binder.getCallingUid() != provider.uid || future.isDone) return
                    try {
                        if (json == null) throw error(context, "dart_tool_error", R.string.studio_tool_error)
                        if (json.length > 64000) throw error(context, "too_large", R.string.studio_tool_reply_large)
                        future.complete(JSONObject(json))
                    } catch (failure: Exception) { future.completeExceptionally(failure) }
                }
            }
            provider.peer.invoke(callId, provider.descriptor.getString("name"), version, args.toString(), reply)
            val deadline = SystemClock.elapsedRealtime() + timeout
            while (true) {
                if (cancelled.asBoolean) throw error(context, "cancelled", R.string.studio_tool_cancelled)
                if (SystemClock.elapsedRealtime() >= deadline) throw error(context, "tool_timeout", R.string.studio_tool_timeout)
                try {
                    val reply = future.get(200, TimeUnit.MILLISECONDS)
                    OperationSchema.result(schema(provider), HostOperations.value(reply.get("result")))
                    return reply
                } catch (_: TimeoutException) { continue }
                catch (failure: ExecutionException) { throw (failure.cause as? HostError ?: error(context, "dart_tool_error", R.string.studio_tool_reply)) }
            }
        } finally {
            synchronized(lock) { pending.remove(callId) }
            if (!future.isDone || future.isCompletedExceptionally) {
                try { provider.peer.cancel(callId) } catch (_: RemoteException) { /* Renderer exited. */ }
            }
        }
    }

    @Suppress("UNCHECKED_CAST")
    private fun schema(provider: Provider) = HostOperations.value(provider.descriptor) as Map<String, Any>
}
