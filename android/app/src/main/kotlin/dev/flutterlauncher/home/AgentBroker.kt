package dev.flutterlauncher.home

import android.content.Context
import android.database.sqlite.SQLiteConstraintException
import org.json.JSONObject
import java.util.concurrent.Executors
import java.util.concurrent.ThreadPoolExecutor

internal class AgentBroker private constructor(private val context: Context) {
    private val store = AgentStore(context).apply { recover() }
    private val models = ModelStore(context)
    private val workers = Executors.newFixedThreadPool(3) as ThreadPoolExecutor
    private val active = mutableMapOf<String, AgentTurn>()
    private val pendingDeletes = mutableSetOf<String>()

    @Synchronized fun call(project: String?, declarations: List<String>, operation: String, args: JSONObject,
                           runtime: String, desktopProfile: String?, nativePanel: Boolean): JSONObject {
        val owner = project.takeUnless { nativePanel }
        when {
            nativePanel && operation == "agent.catalog" -> return JSONObject().put("items", DartAgentTools.catalog(null))
            nativePanel && operation == "agent.importArchive" -> return AgentArchive.restore(context, store, models, args)
            operation == "agent.history" -> return store.history(owner, declarations, args.optLong("before", Long.MAX_VALUE))
        }
        val id = identifier(args, "session")
        if (nativePanel && operation == "agent.exportArchive") return AgentArchive.export(context, store, models, id, args)
        if (nativePanel && operation == "agent.delete") {
            val session = store.session(null, id)
            RunnerDartClient.cancel("agent:" + session.id)
            val run = active[id]
            if (run == null) store.delete(context, session)
            else { pendingDeletes.add(id); cancel(run) }
            return JSONObject().put("deleting", true)
        }
        if (operation == "agent.start" || operation == "agent.send") {
            return submit(requireNotNull(project), owner, declarations, id, args, operation == "agent.start", runtime, desktopProfile, nativePanel)
        }
        var session = store.session(owner, id)
        requireTools(declarations, session.tools, nativePanel, project)
        when {
            operation == "agent.releaseTools" -> {
                RunnerDartClient.cancel("agent:" + session.id)
                return JSONObject()
            }
            nativePanel && operation == "agent.configure" -> {
                val selected = AgentStore.strings(args.getJSONArray("tools"))
                requireTools(declarations, selected, true, project)
                if (selected.isNotEmpty() && !models.get(session.profile).tools) fail("tools_disabled", R.string.agent_err_tools)
                store.configure(session, checkedProjects(args.getJSONObject("projects")), selected)
                RunnerDartClient.cancel("agent:" + session.id)
                session = store.session(null, id)
            }
            operation == "agent.cancel" -> active[id]?.let { if (it.turn == identifier(args, "turn")) cancel(it) }
            operation != "agent.events" -> fail("unsupported", R.string.agent_err_operation)
        }
        return store.events(session, args.optLong("after"), args.optInt("limit", 40))
    }

    private fun submit(project: String, owner: String?, allowed: List<String>, id: String, args: JSONObject,
                       create: Boolean, runtime: String, desktop: String?, panel: Boolean): JSONObject {
        val resume = !create && args.optBoolean("resume")
        val nonce = identifier(args, "turn")
        val task = args.getString("task").trim()
        if (task.length !in 1..16000) fail("invalid_argument", R.string.agent_err_task)
        val revisions = if (args.has("revisions")) args.getJSONObject("revisions") else JSONObject()
        val ordered = revisions.keys().asSequence().associateWith { revisions.get(it) as? String ?: fail("invalid_argument", R.string.agent_err_revision) }.toSortedMap()
        val db = store.writableDatabase
        val session: AgentStore.Session
        val launch: Boolean
        db.beginTransactionNonExclusive()
        try {
            if (create) {
                val selected = AgentStore.strings(args.getJSONArray("tools"))
                requireTools(allowed, selected, panel, project)
                if (!panel && project == ProfileStore.BUILTIN && (!ProjectTools.BUILTIN_READ.containsAll(selected) || ordered.isNotEmpty()))
                    fail("workspace_missing", R.string.agent_err_copy_builtin)
                val profile = models.get(args.getString("profile"))
                if (!profile.tools && selected.isNotEmpty()) fail("tools_disabled", R.string.agent_err_tools)
                try {
                    store.create(id, project, profile.id, profile.binding(), selected, task)
                    if (panel) store.configure(store.session(null, id), checkedProjects(args.getJSONObject("projects")), selected)
                } catch (e: SQLiteConstraintException) {
                    val existing = store.session(owner, id)
                    if (existing.profile != profile.id || existing.tools != selected || !store.isFirstTurn(id, nonce))
                        fail("request_conflict", R.string.agent_err_session_used)
                }
            }
            session = store.session(owner, id)
            requireTools(allowed, session.tools, panel, project)
            if (resume && models.get(session.profile).binding() != session.binding) fail("profile_changed", R.string.agent_err_binding)
            val image = args.optString("image")
            if (image.isNotEmpty()) {
                if (!models.get(session.profile).images) fail("attachment_denied", R.string.agent_vision)
                if (!AgentImages.file(context, session.project, image).isFile) fail("attachment_missing", R.string.agent_image_expired)
            }
            launch = if (resume) store.resume(session, nonce, task, runtime)
                else store.begin(session, nonce, task, JSONObject(ordered).toString(), runtime, image, args.optString("background"))
            if (launch && active.size >= 6) fail("busy", R.string.agent_err_queue)
            db.setTransactionSuccessful()
        } finally { db.endTransaction() }
        if (launch) {
            val run = AgentTurn(context, store, models, session, nonce, task, ordered, runtime, project, desktop, resume, ::finish)
            active[id] = run
            workers.execute(run)
        }
        return JSONObject().put("session", id).put("turn", nonce)
    }

    private fun cancel(run: AgentTurn) {
        if (run.cancel() && workers.remove(run)) finish(run, "cancelled", "", "", JSONObject())
    }
    @Synchronized private fun finish(run: AgentTurn, state: String, answer: String, error: String, detail: JSONObject) {
        val session = run.session
        try { run.finish(state, answer, error, detail) }
        finally {
            active.remove(session.id)
            if (pendingDeletes.remove(session.id)) store.delete(context, session)
        }
    }

    private fun identifier(args: JSONObject, key: String) = args.getString(key).also {
        if (!ID.matches(it)) fail("invalid_argument", R.string.agent_err_id)
    }
    private fun checkedProjects(projects: JSONObject): JSONObject {
        val published = ProjectMetadata.publishedNames(context)
        for (id in projects.keys()) {
            if (projects.getString(id) !in setOf("read", "edit")) fail("invalid_argument", R.string.agent_err_grant)
            if (id != ProfileStore.BUILTIN && id !in published) ShellProjects(context).get(id)
        }
        return projects
    }
    private fun requireTools(allowed: List<String>, selected: List<String>, panel: Boolean, project: String?) {
        for (name in selected) {
            if (panel && name in AgentHostTools.panelTools && name in allowed) continue
            if (DartAgentTools.provided(name)) {
                val descriptor = DartAgentTools.descriptor(name)
                if (!panel && (("agent.registerTool" !in allowed && name !in allowed) || !name.startsWith("dart:$project:") ||
                        descriptor != null && descriptor.optString("project") != project)) fail("undeclared", R.string.agent_err_provider)
            } else {
                if (name !in allowed) throw HostError("undeclared", context.getString(R.string.agent_err_undeclared, name))
                if (name !in HostOperations.get(context).agentTools) throw HostError("unsupported", context.getString(R.string.agent_err_unsupported, name))
            }
        }
        if (selected.size > HostOperations.get(context).agentTools.size + 128 || selected.distinct().size != selected.size)
            fail("invalid_argument", R.string.agent_err_duplicates)
    }
    private fun fail(code: String, message: Int): Nothing = throw HostError(code, context.getString(message))
    companion object {
        private val ID = Regex("[A-Za-z0-9_-]{1,100}")
        private var instance: AgentBroker? = null
        @Synchronized fun get(context: Context?) = instance ?: AgentBroker(requireNotNull(context).applicationContext).also { instance = it }
    }
}
