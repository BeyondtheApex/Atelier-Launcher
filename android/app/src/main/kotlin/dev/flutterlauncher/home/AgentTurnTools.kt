package dev.flutterlauncher.home

import android.content.Context
import android.os.SystemClock
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

internal class AgentTurnTools(private val context: Context, private val store: AgentStore,
    private val session: AgentStore.Session, private val turn: String, private val runtimeProject: String,
    private val desktopProfile: String?, private val profile: () -> ModelStore.Profile, private val cancelled: () -> Boolean) {
    var reconcile = false
    var repeats = 0
        private set
    private var lastCall: String? = null
    private var record: JSONObject? = null
    private var started = 0L
    private fun current() = store.session(null, session.id)

    fun start(id: String, name: String, path: String?, target: String?) {
        started = SystemClock.elapsedRealtime()
        val projects = current().projects
        val item = JSONObject().put("callId", id).put("operation", name)
        if (name !in AgentHostTools.panelTools) (target ?: projects.keys().asSequence().singleOrNull())?.let { item.put("project", it) }
        path?.let { item.put("path", it.take(1024)) }
        record = item
        store.snapshot(session.id, turn, null)
        store.event(session.id, turn, "tool_call", item)
    }
    fun end(id: String, name: String, error: String?) {
        if (record?.optString("callId") != id) start(id, name, null, null)
        val item = requireNotNull(record)
        if (error != null) item.put("outcome", error)
        item.put("durationMs", SystemClock.elapsedRealtime() - started)
        store.event(session.id, turn, "tool_result", item)
        record = null
    }
    private fun mayInvoke(s: AgentStore.Session, project: String, name: String): Boolean {
        if (name in SourceTools.names) {
            val access = s.projects.optString(project)
            return s.managed && profile().tools && SourceTools.allowed(name, access, project == ProfileStore.BUILTIN)
        }
        if (project == ProfileStore.BUILTIN && name == "files.applyPatch")
            return s.managed && s.projects.optString(project) == "edit" && profile().tools && profile().source
        if (name in AutomationTools.names || project == ProfileStore.BUILTIN && name in RunnerDartClient.toolNames) {
            val config = profile()
            return AutomationTools.runtimeAllowed(project, s.projects.optString(project), s.managed,
                config.tools, config.source, config.logs, s.tools, name)
        }
        if (name in GitAgentTools.names) return s.managed && project != ProfileStore.BUILTIN &&
            GitAgentTools.allowed(name, s.projects.optString(project))
        if (project == "scratch") return s.managed && s.projects.length() == 0 && name in RunnerDartClient.toolNames
        if (project == ProfileStore.BUILTIN) {
            if (name !in ProjectTools.BUILTIN_READ) return false
        }
        return when (s.projects.optString(project)) { "edit" -> true; "read" -> name in ProjectTools.READ_ONLY; else -> false }
    }
    private fun catalog(s: AgentStore.Session) = JSONArray().apply {
        for (name in s.tools.filter(DartAgentTools::provided)) {
            val descriptor = DartAgentTools.descriptor(name) ?: continue
            if (s.projects.optString(descriptor.optString("project")) == "edit") put(descriptor)
        }
    }
    private fun panelAllowed(s: AgentStore.Session, name: String): Boolean {
        val config = profile()
        return s.managed && config.tools && name in s.tools && (name != ReferenceQuery.TOOL || config.source)
    }
    fun available(): List<String> {
        val s = current()
        val result = s.tools.filter { name -> name in HostOperations.get(context).agentTools && (mayInvoke(s, "scratch", name) || s.projects.keys().asSequence().any { mayInvoke(s, it, name) }) }.toMutableList()
        result.addAll(AgentHostTools.panelTools.filter { panelAllowed(s, it) })
        result.addAll((GitAgentTools.names + AutomationTools.names).filter { name -> panelAllowed(s, name) && s.projects.keys().asSequence().any { mayInvoke(s, it, name) } })
        if (catalog(s).length() > 0) result.add(DartAgentTools.INVOKE)
        result.addAll(SourceTools.names.filter { name -> name in s.tools && s.projects.keys().asSequence().any { mayInvoke(s, it, name) } })
        return result
    }
    fun grants(): String? {
        val s = current()
        val tools = catalog(s)
        return if (s.managed || tools.length() > 0) JSONObject().put("projects", s.projects).put("providedTools", tools).toString() else null
    }
    fun recoveryMatches(): Boolean {
        val state = store.recovery(session, turn)
        for (expected in state.previews.values) {
            val project = expected.getString("project")
            if (!session.projects.has(project)) return false
            val result = try { AgentHostTools.invoke(context, project, "preview.current", JSONObject().put("session", expected.getString("previewSession"))) as? Map<*, *> }
                catch (e: HostError) { return false }
            if (expected.optString("previewSession") != result?.get("session") || expected.optString("loadedRevision") != result.get("loadedRevision")) return false
        }
        for ((project, expected) in state.files) {
            if (expected.length() == 0 || project == ProfileStore.BUILTIN) continue
            if (!session.projects.has(project)) return false
            if (!ProjectWorkspace.exclusive(context, project) {
                expected.keys().asSequence().all { path -> RunnerSourceClient.fileRevision(context, project, path) == expected.getString(path) }
            }) return false
        }
        return true
    }
    private fun fail(code: String, resource: Int): Nothing = throw HostError(code, context.getString(resource))
    private fun checkActive() { if (cancelled()) fail("cancelled", R.string.agent_err_cancelled) }

    private fun provided(s: AgentStore.Session, args: JSONObject, item: JSONObject): JSONObject {
        val id = args.getString("tool")
        val descriptor = DartAgentTools.descriptor(id) ?: fail("tool_offline", R.string.agent_err_offline)
        val project = descriptor.getString("project")
        if (reconcile || id !in s.tools || s.projects.optString(project) != "edit") fail("undeclared", R.string.agent_err_delegate)
        val version = args.getString("version")
        item.put("project", project).put("provider", descriptor.getString("provider")).put("tool", id).put("version", version)
        val result = DartAgentTools.invoke(context, project, id, version, args.getJSONObject("arguments"), item.getString("callId"), cancelled)
        val latest = current()
        if (id !in latest.tools || latest.projects.optString(project) != "edit") fail("undeclared", R.string.agent_err_revoked)
        val text = if (profile().source) result.toString() else """{"completed":true}"""
        item.put("outcome", "ok").put("preview", text.take(1400))
        return JSONObject().put("text", text)
    }

    fun execute(name: String, args: JSONObject): JSONObject {
        checkActive()
        val item = requireNotNull(record)
        val reply = JSONObject()
        val output = try {
            val s = current()
            if (name == DartAgentTools.INVOKE) return provided(s, args, item)
            if (name in AgentHostTools.panelTools) {
                if (!panelAllowed(s, name) || reconcile && name !in inspection) fail("undeclared", R.string.agent_err_delegate)
                val data = when (name) {
                    AgentWeb.SEARCH -> AgentWeb.search(context, args)
                    AgentWeb.FETCH -> AgentWeb.fetch(args)
                    else -> ReferenceQuery.run(context, args)
                }
                checkActive()
                if (!panelAllowed(current(), name)) fail("undeclared", R.string.agent_err_revoked)
                val text = JSONObject().put("result", data).toString()
                item.put("outcome", "ok").put("resultChars", text.length)
                return reply.put("text", text)
            }
            val target = when {
                !s.managed -> s.project
                args.has("targetProject") -> args.remove("targetProject") as String
                s.projects.length() == 0 && name in RunnerDartClient.toolNames -> "scratch"
                s.projects.length() == 1 -> s.projects.keys().next()
                else -> fail("project_required", R.string.agent_err_target)
            }
            item.put("project", target)
            if (name.startsWith("preview.") && args.has("session")) item.put("previewSession", args.optString("session"))
            if (name !in s.tools || reconcile && name !in inspection || !mayInvoke(s, target, name)) fail("undeclared", R.string.agent_err_delegate)
            val config = profile()
            checkActive()
            if (name == "files.diff") args.put("hunks", true)
            val receipt = if (name == "files.applyPatch") java.util.UUID.randomUUID().toString() else null
            val value = if (name in AutomationTools.names) {
                if (name == AutomationTools.SCRIPT && args.has("path")) {
                    val origin = args.optString("scriptProject", target)
                    fun canRead(): Boolean {
                        val live = current()
                        return !cancelled() && live.managed && live.projects.has(origin) &&
                            "files.read" in live.tools && mayInvoke(live, origin, "files.read") && profile().source
                    }
                    if (!canRead()) fail("undeclared", R.string.agent_err_delegate)
                    val path = args.getString("path")
                    if (args.has("source") || !path.endsWith(".dart")) throw HostError("invalid_argument", "Provide one .dart path or source")
                    val file = RunnerSourceClient.read(context, origin, ProjectOperation("files.read", mapOf("path" to path))) as Map<*, *>
                    if (!canRead()) fail("undeclared", R.string.agent_err_revoked)
                    val body = file["text"] as? String ?: throw HostError("invalid_argument", "Script file not found")
                    args.remove("path")
                    args.remove("scriptProject")
                    args.put("source", body)
                    item.put("scriptProject", origin).put("path", path)
                }
                AutomationTools.invoke(context, target, name, args, "agent:" + session.id, true) { operation ->
                    val live = current()
                    !cancelled() && live.managed && operation in live.tools && mayInvoke(live, target, name) &&
                        mayInvoke(live, target, operation)
                }
            } else if (name in GitAgentTools.names) {
                if (!panelAllowed(s, name)) fail("undeclared", R.string.agent_err_delegate)
                GitAgentTools.invoke(context, target, name, args)
            } else AgentHostTools.invoke(context, target, name, args, session.id, receipt)
            if (receipt != null) item.put("receipt", receipt)
            val selected = ModelToolOutput(context, config.source, config.logs, config.images).select(AgentHostTools.describe(context, name)["modelOutput"], value)
            if (name in setOf("preview.capture", "dart.capture") && config.images && selected is Map<*, *>) {
                val capture = selected["capture"] as String
                val image = AgentImages.keepFrame(context, session.project, File(if (name == "dart.capture") RunnerDartClient.frames(context) else PreviewCapture.directory(context, target), capture))
                reply.put("image", AgentImages.dataUrl(context, session.project, image))
                item.put("capture", capture).put("image", image).put("background", selected["background"])
            }
            if (value is Map<*, *>) {
                if (name.startsWith("preview.") && value["session"] is String && value["loadedRevision"] is String)
                    item.put("previewSession", value["session"]).put("loadedRevision", value["loadedRevision"])
                if (value["revisions"] is Map<*, *>) item.put("revisions", JSONObject.wrap(value["revisions"]))
                if (name == "files.read" && args.has("path") && value["revision"] is String)
                    item.put("revisions", JSONObject().put(args.getString("path"), value["revision"]))
                if (value["id"] is String) item.put("resultId", value["id"])
            }
            JSONObject().put("result", JSONObject.wrap(selected)).also {
                val chars = it.toString().length
                if (chars > 200000) fail("too_large", R.string.agent_err_result)
                item.put("outcome", "ok").put("resultChars", chars)
            }
        } catch (e: Exception) {
            val error = if (name in AgentHostTools.panelTools && e is IllegalArgumentException)
                HostError("invalid_argument", "Check the tool parameters") else HostError.from(e)
            item.put("outcome", error.code)
            JSONObject().put("error", error.code).apply {
                if (name == "files.applyPatch" && error.details is Map<*, *>) put("details", JSONObject(error.details as Map<*, *>))
                if ((name in AgentHostTools.panelTools || name in AutomationTools.names) && e is HostError) put("message", e.message.orEmpty().take(300))
                val hint = when {
                    error.code == "project_required" || error.code == "undeclared" && session.managed ->
                        "Use the exact authorized targetProject ID. Omit targetProject for a single project. Check the project grant and tool selection."
                    name in GitAgentTools.names && error.code == "revision_conflict" -> "Call git.status again and review the changed files or remote before retrying."
                    name in GitAgentTools.names && error.code == "dirty_worktree" -> "Commit the intended changes first or ask the user to stash them in the Changes menu."
                    name in GitAgentTools.names && error.code == "review_required" -> "Ask the user to review the new permissions in Sync."
                    name in GitAgentTools.names && error.code in setOf("ssh_trust_required", "authentication_required") -> "Ask the user to check the remote and credentials in Sync."
                    name == "files.applyPatch" && args.has("checkpoint") && (error.code == "checkpoint_missing" ||
                        error.code == "invalid_argument" && !WorkspaceHistory.validCheckpointId(args.optString("checkpoint"))) ->
                            "Omit checkpoint to create one, or use the id returned by changes.checkpoint."
                    name == "files.search" && error.code == "not_directory" -> "Use a directory such as lib for path, or call files.read for one file."
                    name in setOf("preview.current", "preview.reload") && error.code == "preview_unavailable" -> "Check preview.list for a running JIT target, then use preview.current without a stale session. If none exists, preview.start needs user confirmation."
                    name == "preview.reload" && error.code == "revision_conflict" -> "Refresh session and loadedRevision with preview.current. Each sources value must be the file's post-edit revision. Check files.search or files.read if it changed again."
                    else -> null
                }
                hint?.let { put("hint", it) }
            }
        }
        val text = output.toString()
        item.put("preview", if (text.length > 1400) text.take(1400) + "…" else text)
        reply.put("text", text)
        val signature = name + "\n" + args + "\n" + reply
        val state = output.optJSONObject("result")?.optString("state")
        val polling = name == "dart.read" && state in setOf("compiling", "running")
        repeats = if (!polling && signature == lastCall) repeats + 1 else 1
        lastCall = signature
        return reply
    }
    companion object {
        val inspection = setOf(AutomationTools.TARGETS, ReferenceQuery.TOOL, "files.list", "files.search", "files.read", "files.diff", "changes.list",
            "preview.list", "preview.current", "diagnostics.read", "build.status", "dart.list", "dart.read") + GitAgentTools.read
    }
}
