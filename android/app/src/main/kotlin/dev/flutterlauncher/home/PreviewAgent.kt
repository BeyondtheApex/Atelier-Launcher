package dev.flutterlauncher.home

import androidx.compose.runtime.*
import android.app.Activity
import android.content.Context
import android.os.Bundle
import android.os.IBinder
import dev.flutterlauncher.contract.IPreviewQueries
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

/** One user-selected model and a private alias table for this renderer session. The management process owns all turns. */
internal class PreviewAgent(private val context: Context, private val project: String, private val capabilities: ShellCapabilities, private val session: String) {
    private data class Model(val id: String, val name: String, val binding: String, val alias: String)
    private data class Chat(val id: String, val order: Long, val title: String, var turn: String? = null)
    private var model by mutableStateOf<Model?>(null)
    val modelName get() = model?.name
    private val chats = linkedMapOf<String, Chat>()
    private val engine = UUID.randomUUID().toString()
    private var renderer: IBinder? = null
    private var peerUid = -1
    private val registered = mutableSetOf<String>()
    private val modelRequests = mutableMapOf<String, String>()
    private var ordinal = 0L
    private val tools = capabilities.declarations().keys.intersect(setOf(
        "files.list", "files.read", "files.search", "files.diff", "files.applyPatch", "changes.list",
        "changes.checkpoint", "changes.restore", "agent.registerTool", "preview.list", "preview.display", "preview.current", "preview.frameStats", "preview.capture", "preview.reload",
        "dart.capture", "dart.media", "dart.reload", "dart.list", "dart.start", "dart.read", "dart.input", "dart.cancel"
    ))

    val modelId get() = model?.id
    fun profiles() = ModelStore(context).use { it.profiles() }
    fun disclosure(profile: ModelStore.Profile) =
        context.getString(R.string.preview_agent_disclosure, profile.name, tools.sorted().joinToString(", "))

    @Synchronized fun select(profile: ModelStore.Profile?) {
        closeChats()
        model = profile?.let { Model(it.id, it.name, it.binding(), UUID.randomUUID().toString()) }
    }

    @Synchronized fun panelScope(activity: Activity, aot: Boolean): AgentOverlay.Scope {
        val mode = if (aot) AgentOverlay.Mode.AOT else AgentOverlay.Mode.JIT
        val selected = tools.filter { it != "agent.registerTool" } + registered
        return AgentOverlay.scope(activity, project, null, mode).copy(tools = selected, nativePanel = false)
    }

    @Synchronized fun bindTool(register: Boolean, descriptor: String, peer: IBinder, uid: Int): Any {
        val method = if (register) "agent.registerTool" else "agent.unregisterTool"
        if (!capabilities.allows(method)) throw HostError("undeclared", "项目未声明 $method")
        // Publishing a handler does not grant any model access. Each caller
        // still needs the exact tool grant plus an editable project.
        require(descriptor.length <= 16000)
        val args = JSONObject(descriptor)
        OperationSchema.arguments(HostOperations.get(context).describe(method), HostOperations.value(args))
        if (renderer != null && renderer != peer) throw HostError("invalid_scope", "工具不属于此预览引擎")
        val result = toolRequest(method, args.put("session", session), peer, uid)
        if (register) {
            renderer = peer
            peerUid = uid
            registered.add(result.getString("id"))
        } else registered.remove(result.getString("id"))
        return HostOperations.value(result)!!
    }

    private fun toolRequest(method: String, args: JSONObject, peer: IBinder, uid: Int): JSONObject {
        val extras = Bundle().apply {
            putString("json", args.toString())
            putString("engine", engine)
            putBinder("peer", peer)
            putInt("peerUid", uid)
        }
        val result = context.contentResolver.call(ModelProvider.URI, method, project, extras)
            ?: throw HostError("tool_offline", context.getString(R.string.agent_offline))
        result.getString("error")?.let { throw HostError(it, context.getString(R.string.ui_operation_failed)) }
        return JSONObject(result.getString("json"))
    }

    @Synchronized fun close() {
        renderer?.let { runCatching { toolRequest("disconnect", JSONObject(), it, peerUid) } }
        registered.clear()
        renderer = null
        closeChats()
    }

    private fun closeChats() {
        for (chat in chats.values) chat.turn?.let { turn ->
            runCatching { broker("agent.cancel", JSONObject().put("session", chat.id).put("turn", turn)) }
        }
        for (id in modelRequests.values) runCatching { broker("ai.cancel", JSONObject().put("requestId", id)) }
        modelRequests.clear()
        model = null
        for (chat in chats.values) runCatching { broker("agent.releaseTools", JSONObject().put("session", chat.id)) }
        chats.clear()
    }

    @Synchronized fun invoke(operation: Int, arguments: String): Any {
        require(arguments.length <= 65536)
        val method = when (operation) {
            IPreviewQueries.MODEL_CAPABILITIES -> "ai.capabilities"
            IPreviewQueries.MODEL_GENERATE -> "ai.generate"
            IPreviewQueries.MODEL_STREAM -> "ai.stream"
            IPreviewQueries.MODEL_EVENTS -> "ai.events"
            IPreviewQueries.MODEL_CANCEL -> "ai.cancel"
            IPreviewQueries.MODEL_LIST -> "ai.profiles"
            IPreviewQueries.AGENT_START -> "agent.start"
            IPreviewQueries.AGENT_SEND -> "agent.send"
            IPreviewQueries.AGENT_EVENTS -> "agent.events"
            IPreviewQueries.AGENT_CANCEL -> "agent.cancel"
            IPreviewQueries.AGENT_HISTORY -> "agent.history"
            else -> throw HostError("unsupported", "不支持的预览 Agent 操作")
        }
        if (!capabilities.allows(method)) throw HostError("undeclared", "项目未声明 $method")
        val args = JSONObject(arguments)
        if (args.has("image") || args.has("background"))
            throw HostError("attachment_denied", context.getString(R.string.agent_vision))
        val definition = HostOperations.get(context).describe(method)
        OperationSchema.arguments(definition, HostOperations.value(args))
        val (selection, profile) = requireSelection()
        if (operation == IPreviewQueries.MODEL_LIST) return listOf(mapOf("id" to selection.alias, "name" to selection.name,
            "model" to profile.model, "streaming" to profile.streaming, "tools" to profile.tools))
        if (operation == IPreviewQueries.MODEL_CAPABILITIES) {
            if (args.getString("profile") != selection.alias) throw HostError("invalid_scope", "模型不属于此预览会话")
            val info = profile.publicInfo().put("id", selection.alias)
            info.remove("endpoint")
            return HostOperations.value(info)!!
        }
        if (method in modelMethods) return modelRequest(method, args, selection)
        if (operation == IPreviewQueries.AGENT_HISTORY) {
            val before = args.optLong("before", Long.MAX_VALUE)
            val page = chats.entries.toList().asReversed().filter { it.value.order < before }.take(41)
            return mapOf("items" to page.take(40).map { (alias, chat) ->
                mapOf("cursor" to chat.order, "session" to alias, "title" to chat.title, "profile" to selection.alias)
            }, "next" to if (page.size == 41) page[39].value.order else 0L)
        }
        val external = args.getString("session")
        require(external.matches(Regex("[A-Za-z0-9_-]{1,100}")))
        val existing = chats[external]
        val chat = if (operation == IPreviewQueries.AGENT_START) {
            if (args.getString("profile") != selection.alias) throw HostError("invalid_scope", "模型不属于此预览会话")
            val requested = args.getJSONArray("tools")
            require((0 until requested.length()).all {
                val name = requested.getString(it)
                name in registered || (name != "agent.registerTool" && name in tools)
            })
            if (existing == null && chats.size >= 128) throw HostError("busy", "预览会话过多")
            args.put("profile", selection.id)
            existing ?: Chat(UUID.randomUUID().toString(), ++ordinal, args.getString("task").take(120))
        } else existing ?: throw HostError("session_missing", "会话不属于此预览窗口")
        args.put("session", chat.id)
        val result = broker(method, args)
        if (operation == IPreviewQueries.AGENT_START || operation == IPreviewQueries.AGENT_SEND) {
            chats[external] = chat
            chat.turn = args.getString("turn")
            return mapOf("session" to external, "turn" to chat.turn!!)
        }
        val state = result.getString("state")
        if (state !in setOf("running", "queued")) chat.turn = null
        val events = result.getJSONArray("items")
        val public = JSONArray()
        for (index in 0 until events.length()) {
            val event = events.getJSONObject(index)
            val payload = event.getJSONObject("data")
            val fields = JSONObject()
            // Provider diagnostics, request settings, tool payloads and host paths stay in the management journal.
            when (event.getString("kind")) {
                "text", "user" -> fields.put("text", payload.optString("text"))
                "error", "interrupted" -> fields.put("code", payload.optString("code", "interrupted"))
            }
            public.put(JSONObject().put("id", event.getLong("id")).put("turn", event.getString("turn"))
                .put("timeMs", event.getLong("timeMs")).put("kind", event.getString("kind")).put("data", fields))
        }
        return mapOf("session" to external, "turn" to result.getString("turn"), "state" to state,
            "profile" to selection.alias, "items" to HostOperations.value(public), "cursor" to result.getLong("cursor"),
            "more" to result.getBoolean("more"))
    }

    private val modelMethods = setOf("ai.generate", "ai.stream", "ai.events", "ai.cancel")

    private fun modelRequest(method: String, args: JSONObject, selection: Model): Any {
        val external = args.getString("requestId")
        require(external.matches(Regex("[a-zA-Z0-9_-]{1,100}")))
        val start = method == "ai.generate" || method == "ai.stream"
        if (start) {
            if (args.getString("profile") != selection.alias) throw HostError("invalid_scope", "模型不属于此预览会话")
            val attachments = args.optJSONArray("attachments")
            if (attachments != null && (0 until attachments.length()).any {
                attachments.getJSONObject(it).getString("type") !in setOf("source", "image")
            }) throw HostError("attachment_denied", "请选择当前草稿内的附件")
            args.put("profile", selection.id)
        }
        val id = modelRequests[external] ?: run {
            if (!start) throw HostError("request_missing", "请求不属于此预览会话")
            if (modelRequests.size >= 256) throw HostError("busy", "预览请求已达上限")
            UUID.randomUUID().toString()
        }
        args.put("requestId", id)
        val response = broker(method, args)
        if (start) modelRequests[external] = id
        return HostOperations.value(response.put("requestId", external))!!
    }

    private fun requireSelection(): Pair<Model, ModelStore.Profile> {
        val selection = model ?: throw HostError("permission_missing", context.getString(R.string.preview_agent_select))
        // An edit to a model endpoint or its disclosure policy requires a fresh user choice.
        val profile = ModelStore(context).use { it.get(selection.id) }
        if (profile.binding() != selection.binding) {
            close()
            throw HostError("profile_changed", context.getString(R.string.preview_agent_select))
        }
        return selection to profile
    }

    private fun broker(method: String, args: JSONObject): JSONObject {
        val extras = Bundle().apply {
            putString("json", args.toString())
            putString("runtime", "preview")
            putStringArrayList("declarations", ArrayList(tools))
        }
        val reply = context.contentResolver.call(ModelProvider.URI, method, project, extras)
            ?: throw HostError("unavailable", "Agent 服务不可用")
        reply.getString("error")?.let { throw HostError(it, context.getString(R.string.ui_operation_failed)) }
        return JSONObject(reply.getString("json"))
    }
}
