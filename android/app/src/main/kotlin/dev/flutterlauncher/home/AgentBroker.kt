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
    private var recoveryNeeded = true

    private fun recoverPoints() {
        if (!recoveryNeeded) return
        for ((point, review) in store.pendingRestores()) {
            val git = ProjectGit(context, point.project)
            if (git.published(review)) store.finishRestore(point, true) else store.clearRestore(point)
        }
        recoveryNeeded = false
    }

    @Synchronized fun call(project: String?, declarations: List<String>, operation: String, args: JSONObject,
                           runtime: String, desktopProfile: String?, nativePanel: Boolean): JSONObject {
        recoverPoints()
        val owner = project.takeUnless { nativePanel }
        when {
            nativePanel && operation == "agent.catalog" -> return JSONObject().put("items", DartAgentTools.catalog(null))
            nativePanel && operation == "agent.importArchive" -> return AgentArchive.restore(context, store, models, args)
            nativePanel && operation == "agent.points" -> return store.pointHistory(
                args.optLong("before", Long.MAX_VALUE), args.optString("project"), args.optString("session"))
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
            nativePanel && operation in setOf("agent.savePoint", "agent.previewPoint", "agent.restorePoint", "agent.removePoint") ->
                return checkpoint(session, operation, args)
            nativePanel && operation in setOf("agent.undoPreview", "agent.undoConfirm") ->
                return undo(session, args, operation == "agent.undoConfirm")
            operation == "agent.releaseTools" -> {
                RunnerDartClient.cancel("agent:" + session.id)
                return JSONObject()
            }
            nativePanel && operation == "agent.settings" -> {
                if (id in active || session.state in setOf("queued", "running")) fail("busy", R.string.agent_settings_busy)
                checkVersion(session, args)
                val selected = AgentStore.strings(args.getJSONArray("selection"))
                requireTools(declarations, selected, true, project)
                val profile = models.get(args.getString("profile"))
                if (profile.binding() != args.getString("binding") ||
                    profile.id == session.profile && profile.binding() != session.binding)
                    fail("profile_changed", R.string.agent_err_binding)
                store.settings(session, profile, args.getString("effort"), selected)
                RunnerDartClient.cancel("agent:" + session.id)
                session = store.session(null, id)
            }
            nativePanel && operation == "agent.configure" -> {
                checkVersion(session, args)
                val selected = session.tools
                requireTools(declarations, selected, true, project)
                if (selected.isNotEmpty() && !models.get(session.profile).tools) fail("tools_disabled", R.string.agent_err_tools)
                store.configure(session, checkedProjects(args.getJSONObject("projects")), selected)
                RunnerDartClient.cancel("agent:" + session.id)
                session = store.session(null, id)
            }
            operation == "agent.cancel" -> active[id]?.let { if (it.turn == identifier(args, "turn")) cancel(it) }
            operation != "agent.events" -> fail("unsupported", R.string.agent_err_operation)
        }
        return store.events(session, args.optLong("after"), args.optInt("limit", 40)).also {
            if (nativePanel) it.put("preferences", session.preferences.data)
        }
    }

    private fun checkpoint(session: AgentStore.Session, op: String, args: JSONObject): JSONObject {
        fun stale(): Nothing = fail("revision_conflict", R.string.agent_undo_stale)
        val save = op == "agent.savePoint"
        val point = if (save) null else store.point(args.getString("point"))
        if (point != null && point.session != session.id) stale()
        val project = point?.project ?: args.getString("project")
        if (project == ProfileStore.BUILTIN || session.projects.optString(project) != "edit")
            fail("undeclared", R.string.agent_point_access)
        if (session.id in active || session.turn.isEmpty() || save && session.state == "interrupted" ||
            active.values.any { store.session(null, it.session.id).projects.optString(project) == "edit" })
            fail("busy", R.string.agent_undo_busy)
        if (op == "agent.removePoint") {
            requireNotNull(point)
            if (args.getLong("event") != point.event || args.getString("project") != project) stale()
            // Invalidate the chat binding first. Cleanup must never break a live checkpoint.
            store.removePoint(point)
            val cleaned = try { ProjectGit(context, project).removeCheckpoint(point.point); true }
                catch (_: Exception) { false }
            return JSONObject().put("cleaned", cleaned)
        }
        if (args.getLong("last") != store.lastEvent(session.id)) stale()
        val git = ProjectGit(context, project)
        if (!git.exists) fail("workspace_missing", R.string.agent_point_repo)
        val page = git.page(0)
        if (point == null) {
            val title = args.optString("title").trim().filterNot(Char::isISOControl).take(100)
                .ifBlank { context.getString(R.string.agent_point) }
            store.savePoint(session, project, git.checkpoint(page, title))
            return JSONObject()
        }
        val saved = git.checkpoint(point.point)
        val plan = git.checkpointPlan(page, saved)
        val peers = store.affected(point)
        val changed = plan.changed
        if (op == "agent.previewPoint") {
            val impact = store.pointImpact(point)
            val delta = git.checkpointChanges(plan)
            val result = JSONObject().put("point", saved.id).put("title", saved.title).put("project", project)
                .put("snapshot", plan.snapshot).put("branch", plan.branch).put("last", store.lastEvent(session.id))
                .put("crossed", plan.crossed).put("savedBranch", saved.branch).put("savedHead", saved.head)
                .put("currentHead", page.info.head)
                .put("turn", point.turn).put("rounds", impact.rounds).put("later", impact.points)
                .put("untouched", org.json.JSONArray(impact.otherProjects.toList())).put("peers", if (changed) peers.size else 0)
                .put("work", org.json.JSONArray(delta.first.map { it.file }))
                .put("index", org.json.JSONArray(delta.second.map { it.file }))
            if (result.toString().length > 64000) fail("too_large", R.string.agent_undo_large)
            return result
        }
        if (!plan.matches(args.getString("branch"), args.getString("snapshot")) ||
            changed && args.getInt("peers") != peers.size) stale()
        if (changed) {
            val review = git.restorePoint(page, plan, saved.title, context.getString(R.string.git_point_backup))
            store.prepareRestore(point, review.id)
            recoveryNeeded = true
            try { git.publishForAgent(review) } finally { recoverPoints() }
        } else store.finishRestore(point, false)
        return JSONObject()
    }

    private fun undo(session: AgentStore.Session, args: JSONObject, confirm: Boolean): JSONObject {
        if (session.id in active || session.state in setOf("queued", "running", "interrupted"))
            fail("busy", R.string.agent_undo_busy)
        val turn = identifier(args, "turn")
        val range = store.undoRange(session.id, turn)
        if (!range.complete) fail("undo_unavailable", R.string.agent_undo_incomplete)
        if (range.patches.size > 1) fail("undo_unavailable", R.string.agent_undo_projects)
        val project = range.patches.keys.singleOrNull().orEmpty()
        if (confirm && (args.getLong("last") != range.last || args.getString("project") != project))
            fail("revision_conflict", R.string.agent_undo_stale)
        val result = if (project.isEmpty()) {
            if (confirm && args.getString("token") != "chat") fail("revision_conflict", R.string.agent_undo_stale)
            mapOf("actions" to emptyMap<String, String>(), "token" to "chat")
        } else {
            if (project == ProfileStore.BUILTIN || session.projects.optString(project) != "edit" ||
                "changes.restore" !in session.tools) fail("undeclared", R.string.agent_undo_permission)
            if (active.values.any { store.session(null, it.session.id).projects.optString(project) == "edit" })
                fail("busy", R.string.agent_undo_busy)
            val request = mutableMapOf<String, Any>("receipts" to range.patches.getValue(project))
            if (confirm) request["token"] = args.getString("token")
            DraftTransfer.invoke(context, project, ProjectOperation("changes.agentUndo", request))
        }
        if (confirm) {
            val keep = if (args.optBoolean("edit")) range.original.map { it.id }.toSet() else emptySet()
            store.rewind(session, turn, keep)
            return JSONObject().put("count", (result["actions"] as Map<*, *>).size)
        }
        val preview = JSONObject(result).put("project", project).put("last", range.last)
            .put("turn", turn).put("rounds", range.rounds).put("other", org.json.JSONArray(range.other))
        if (preview.toString().length > 64000) fail("too_large", R.string.agent_undo_large)
        return preview
    }

    private fun checkVersion(session: AgentStore.Session, args: JSONObject) {
        if (session.preferences.version != args.optLong("settingsVersion", 0))
            fail("revision_conflict", R.string.agent_settings_stale)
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
                    if (panel) {
                        if (args.optString("binding", profile.binding()) != profile.binding()) fail("profile_changed", R.string.agent_err_binding)
                        val selection = args.optJSONArray("selection")?.let { AgentStore.strings(it) } ?: selected
                        requireTools(allowed, selection, true, project)
                        if (profile.tools && selection != selected) fail("invalid_argument", R.string.agent_err_tools)
                        val fresh = store.session(null, id)
                        store.configure(fresh, checkedProjects(args.getJSONObject("projects")), selected)
                        store.settings(fresh, profile, args.optString("effort", profile.effort), selection)
                    }
                } catch (e: SQLiteConstraintException) {
                    val existing = store.session(owner, id)
                    if (existing.profile != profile.id || existing.tools != selected || !store.isFirstTurn(id, nonce))
                        fail("request_conflict", R.string.agent_err_session_used)
                }
            }
            session = store.session(owner, id)
            if (!create && panel) checkVersion(session, args)
            requireTools(allowed, session.tools, panel, project)
            if (resume && models.get(session.profile).binding() != session.binding) fail("profile_changed", R.string.agent_err_binding)
            val photos = AgentAttachments.read(args)
            if (photos.isNotEmpty() && !models.get(session.profile).images) fail("attachment_denied", R.string.agent_vision)
            for (photo in photos) {
                if (!AgentImages.file(context, session.project, photo.id).isFile) fail("attachment_missing", R.string.agent_image_expired)
            }
            launch = if (resume) store.resume(session, nonce, task, runtime)
                else store.begin(session, nonce, task, JSONObject(ordered).toString(), runtime, photos)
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
            if (panel && (name in SourceTools.names || name in AgentHostTools.panelTools || name in GitAgentTools.names || name in AutomationTools.names) && name in allowed) continue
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
