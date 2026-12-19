package dev.flutterlauncher.home

import android.app.Activity
import android.content.Context
import android.content.res.Configuration
import android.net.Uri
import android.os.Bundle
import androidx.compose.runtime.*
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.withLock
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.Locale
import java.util.UUID

internal class AgentPanelState(private val activity: Activity, val scope: AgentOverlay.Scope) {
    private val lifetime = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val prefs = activity.getSharedPreferences("agent-panels", 0)
    private val key = if (scope.nativePanel) "native-session" else scope.project + "/" + scope.mode + "/" + scope.tools.hashCode()
    val allowed = if (scope.nativePanel) HostOperations.get(activity).agentTools + SourceTools.names + AgentHostTools.panelTools + GitAgentTools.names + AutomationTools.names else scope.tools
    var models by mutableStateOf(emptyList<ModelStore.Profile>())
    private var modelId by mutableStateOf<String?>(null)
    private var modelVersion = 0
    private val modelLock = kotlinx.coroutines.sync.Mutex()
    private var preferredId by mutableStateOf<String?>(null)
    val defaultModel get() = models.find { it.id == preferredId } ?: models.firstOrNull()
    val scriptTools = setOf("dart.start", "dart.reload", AutomationTools.SCRIPT)
    var skipScriptNotice: Boolean
        get() = prefs.getBoolean("skip-runner-notice", false)
        set(value) { prefs.edit().putBoolean("skip-runner-notice", value).apply() }
    private val defaultsKey = "$key/default-tools"
    private fun readDefaultTools(): List<String> =
        prefs.getStringSet(defaultsKey, null)?.filter { it in allowed || scope.nativePanel && DartAgentTools.provided(it) }
            ?.sorted() ?: scope.tools.distinct().filterNot { it in scriptTools }
    var defaultTools by mutableStateOf(readDefaultTools())
        private set
    var preferences by mutableStateOf(AgentPreferences())
        private set
    var configuring by mutableStateOf(false)
        private set
    val canConfigure get() = !sending && !running && !undoBusy && !configuring && loaded &&
        (session == null || scope.nativePanel && modelId != null)
    private var localModel = false
    private var localTools = false
    val effort get() = model?.let { preferences.effort(it.id, if (session == null) it.effort else "") }.orEmpty()
    val selection get() = if (session == null) tools.toList() else preferences.selection(tools.toList())

    fun saveDefaultTools(selected: List<String>) {
        defaultTools = selected.distinct()
        prefs.edit().putStringSet(defaultsKey, defaultTools.toSet()).apply()
        if (session == null && !localTools) {
            tools.clear(); tools.addAll(defaultTools)
        }
    }

    fun defaultEffort(value: String) {
        val current = defaultModel ?: return
        modelVersion++
        models = models.map { if (it.id == current.id) it.copy(effort = value) else it }
        launch {
            withContext(NonCancellable) {
                modelLock.withLock { withContext(Dispatchers.IO) { ModelStore(activity).use { it.setEffort(current.id, value) } } }
            }
        }
    }

    fun configureChat(profile: ModelStore.Profile, level: String, selected: List<String>, changedTools: Boolean = false) {
        if (!canConfigure) return
        val id = session
        if (id == null) {
            if (changedTools) localTools = true else localModel = true
            modelId = profile.id
            preferences = preferences.update(profile.id, level, selected)
            tools.clear()
            tools.addAll(selected)
            return
        }
        val args = JSONObject().put("session", id).put("profile", profile.id).put("binding", profile.binding())
            .put("settingsVersion", preferences.version).put("effort", level).put("selection", JSONArray(selected))
        configuring = true
        permissionsVersion++
        poll?.cancel()
        launch {
            try {
                val result = permissionLock.withLock { call("agent.settings", args) }
                if (session == id) readSettings(result)
            } finally {
                configuring = false
                refresh()
            }
        }
    }

    private fun readSettings(page: JSONObject) {
        modelId = page.getString("profile")
        preferences = AgentPreferences(page.optJSONObject("preferences") ?: JSONObject())
        tools.clear(); tools.addAll(AgentStore.strings(page.getJSONArray("tools")))
    }

    fun chooseModel(profile: ModelStore.Profile) {
        if (sending) return
        preferredId = profile.id
        modelVersion++
        launch {
            withContext(NonCancellable) {
                modelLock.withLock {
                    withContext(Dispatchers.IO) { ModelStore(activity).use { it.setDefaultModel(profile.id) } }
                }
            }
        }
        if (session == null && !localModel) modelId = profile.id
    }
    val model get() = models.find { it.id == modelId }
    val projects = mutableStateMapOf(scope.project to "edit")
    val tools = mutableStateListOf<String>().apply { addAll(defaultTools) }
    var projectNames by mutableStateOf(emptyMap<String, String>())
    var toolNames by mutableStateOf(emptyMap<String, String>())
        private set
    var loadingTools by mutableStateOf(false)
        private set
    var toolCatalogError by mutableStateOf<String?>(null)
        private set
    val history = mutableStateListOf<JSONObject>()
    var next by mutableLongStateOf(0)
    var tab by mutableStateOf("chat")
    var notice by mutableStateOf("")
    var session by mutableStateOf<String?>(null)
        private set
    var turn by mutableStateOf("")
    var running by mutableStateOf(false)
    var loaded by mutableStateOf(false)
    var sending by mutableStateOf(false)
    var undoPreview by mutableStateOf<JSONObject?>(null)
    var undoBusy by mutableStateOf(false)
        private set

    var rewindVersion by mutableIntStateOf(0)
        private set
    var editVersion by mutableIntStateOf(0)
        private set
    var canRewind by mutableStateOf(emptySet<String>())
        private set

    val points = mutableStateListOf<JSONObject>()
    var pointPreview by mutableStateOf<JSONObject?>(null)
    val staleProjects = mutableStateListOf<String>()
    var pointJump by mutableStateOf<String?>(null)
    private var pendingPoint: String? = null
    var pointHistory by mutableStateOf(false)
    var projectFilter by mutableStateOf("")
    var sessionFilter by mutableStateOf("")
    var sessionLabel by mutableStateOf("")
    var historyLoading by mutableStateOf(false)

    fun locatePoint(point: JSONObject) {
        if (!scope.nativePanel || configuring || undoBusy || sending || imageBusy) return
        val id = point.optString("session").ifEmpty { session ?: return }
        if (id != session) select(id)
        tab = "chat"
        pointJump = null
        pendingPoint = point.getString("point")
        refresh()
    }

    fun removePoint(row: JSONObject) {
        if (!scope.nativePanel || undoBusy || sending) return
        undoBusy = true
        notice = ""
        launch {
            try {
                val result = call("agent.removePoint", row)
                if (!result.getBoolean("cleaned")) notice = activity.getString(R.string.agent_point_cleanup)
                if (session == row.getString("session")) refresh()
            } finally {
                undoBusy = false
                if (tab == "history" && pointHistory) browse(checkpoints = true)
            }
        }
    }

    val editableProjects get() = projects.filter { it.value == "edit" && it.key != ProfileStore.BUILTIN }.keys.toList()

    fun checkpoint(op: String, payload: JSONObject) {
        val id = session ?: return
        if (configuring || undoBusy || imageBusy || sending || running) return
        val args = JSONObject(payload.toString()).put("session", id)
        if (!args.has("last")) args.put("last", cursor)
        pointPreview = null
        undoBusy = true
        notice = ""
        launch {
            try {
                val result = call(op, args)
                if (id == session) when (op) {
                    "agent.previewPoint" -> pointPreview = result
                    "agent.restorePoint" -> {
                        poll?.cancel()
                        resetSelection(id)
                        rewindVersion++
                        refresh()
                    }
                    else -> refresh()
                }
            } catch (error: HostError) {
                if (session == id) { notice = error.message.orEmpty(); refresh() }
            } finally { undoBusy = false }
        }
    }

    private fun updateRewindMarkers() {
        val eligible = mutableSetOf<String>()
        val targets = mutableSetOf<String>()
        for (id in order.asReversed()) {
            val entry = turns[id] ?: break
            if (entry.prompt.isEmpty() || !entry.patchComplete) break
            targets.addAll(entry.patchProjects)
            if (targets.size > 1 || targets.any { projects[it] != "edit" || "changes.restore" !in tools }) break
            eligible.add(id)
        }
        canRewind = eligible
    }

    fun undo(turnId: String, edit: Boolean, preview: JSONObject? = null) {
        val id = session ?: return
        val entry = turns[turnId] ?: return
        if (configuring || sending || running || undoBusy || imageBusy) return
        if (edit && (text.isNotBlank() || photos.isNotEmpty())) {
            notice = activity.getString(R.string.agent_edit_draft)
            return
        }
        val args = JSONObject().put("session", id).put("turn", turnId).put("edit", edit)
        if (preview != null) for (key in listOf("last", "project", "token")) args.put(key, preview.get(key))
        undoBusy = true
        undoPreview = null
        notice = ""
        launch {
            try {
                val result = call(if (preview == null) "agent.undoPreview" else "agent.undoConfirm", args)
                if (session == id) {
                    if (preview == null) undoPreview = result.put("edit", edit)
                    else {
                        poll?.cancel()
                        resetSelection(id)
                        rewindVersion++
                        if (edit) {
                            text = entry.prompt
                            photos.addAll(entry.photos)
                            saveDraft()
                            editVersion++
                        }
                        refresh()
                    }
                }
            } catch (error: HostError) {
                if (session == id) notice = error.message.orEmpty()
            } finally { undoBusy = false }
        }
    }

    private var pendingImages by mutableIntStateOf(0)
    private val imageLock = kotlinx.coroutines.sync.Mutex()
    val imageBusy get() = pendingImages > 0
    val photos = mutableStateListOf<AgentAttachment>()
    val incompatibleImages get() = photos.isNotEmpty() && model?.images != true
    val editor = TextFieldState()
    var text: String
        get() = editor.text.toString()
        set(value) { editor.setTextAndPlaceCursorAtEnd(value) }
    var owner by mutableStateOf(scope.project)
    var title by mutableStateOf("")
    val turns = mutableStateMapOf<String, AgentTranscriptTurn>()
    val order = mutableStateListOf<String>()
    val budget = AgentContextState()
    private var cursor by mutableLongStateOf(0)
    private var active = false
    private var poll: Job? = null
    private var opening: Job? = null
    private var historyJob: Job? = null
    private var importVersion = 0
    private var permissionsVersion = 0
    private val permissionLock = kotlinx.coroutines.sync.Mutex()

    init {
        if (!scope.nativePanel && !prefs.contains(key)) {
            val zh = activity.createConfigurationContext(Configuration(activity.resources.configuration).apply { setLocale(Locale.SIMPLIFIED_CHINESE) })
            val old = scope.project + "/" + scope.modeLabel(zh) + "/" + scope.tools.hashCode()
            if (prefs.contains(old)) prefs.edit().putString(key, prefs.getString(old, null)).remove(old).apply()
        }
    }
    private fun draftKey() = key + "/draft/" + (session ?: "new")
    private fun restoreDraft() {
        val saved = prefs.getString(draftKey(), null)?.let { runCatching { JSONObject(it) }.getOrNull() }
        text = saved?.optString("text").orEmpty()
        photos.clear()
        if (saved != null) photos.addAll(AgentAttachments.read(saved))
        owner = saved?.optString("owner", scope.project) ?: scope.project
    }
    fun saveDraft() {
        val edit = prefs.edit()
        if (text.isBlank() && photos.isEmpty()) edit.remove(draftKey())
        else edit.putString(draftKey(), AgentAttachments.put(JSONObject().put("text", text).put("owner", owner), photos).toString())
        edit.apply()
    }
    fun open() {
        active = true
        if (!sending) {
            val savedSession = prefs.getString(key, null)
            if (savedSession != session) resetSelection(savedSession)
            restoreDraft()
        }
        opening?.cancel()
        opening = launch {
            val version = modelVersion
            val data = withContext(Dispatchers.IO) {
                modelLock.withLock { ModelStore(activity).use { it.profiles() to it.defaultModel() } } to buildMap {
                    put(ProfileStore.BUILTIN,activity.getString(R.string.ui_built_in_portrait_desktop))
                    putAll(ProjectMetadata.publishedNames(activity))
                    ShellProjects(activity).list().forEach { put(it.id(),it.name()) }
                }
            }
            models = data.first.first
            projectNames = data.second
            title = activity.getString(R.string.project_mode, projectNames[scope.project] ?: scope.project, scope.modeLabel(activity))
            if (version == modelVersion) preferredId = data.first.second
            defaultTools = readDefaultTools()
            if (session == null) {
                if (!localModel) modelId = defaultModel?.id
                if (!localTools) { tools.clear(); tools.addAll(defaultTools) }
            }
            loaded = true
            refresh()
        }
    }
    fun pause() {
        if (!active) return
        active = false
        saveDraft()
        poll?.cancel()
    }
    fun close() { pause(); lifetime.cancel() }
    private fun launch(block: suspend () -> Unit) = lifetime.launch {
        try { block() } catch (cancel: CancellationException) { throw cancel }
        catch (error: Exception) { notice = if (error is HostError) explainAgentError(activity, error.code) + " " + error.message else error.localizedMessage.orEmpty() }
    }
    private suspend fun call(op: String, args: JSONObject) = withContext(Dispatchers.IO) {
        val extras = Bundle().apply {
            putString("json", args.toString())
            putString("runtime", scope.description(activity))
            if (scope.mode != AgentOverlay.Mode.WORKSPACE) putString("desktopProfile", scope.profile)
            putBoolean("nativePanel", scope.nativePanel)
            putStringArrayList("declarations", ArrayList(allowed))
        }
        val response = activity.contentResolver.call(ModelProvider.URI, op, scope.project, extras)
            ?: throw HostError("unavailable", activity.getString(R.string.ui_model_service_unavailable))
        if (response.containsKey("error")) throw HostError(response.getString("error") ?: "host_failure", response.getString("message"))
        JSONObject(response.getString("json") ?: throw HostError("unavailable", activity.getString(R.string.ui_model_service_unavailable)))
    }
    fun select(id: String?) {
        if (sending || undoBusy || configuring) return
        saveDraft()
        resetSelection(id)
        if (id == null) {
            val version = modelVersion
            launch {
                val saved = modelLock.withLock {
                    withContext(Dispatchers.IO) { ModelStore(activity).use { it.defaultModel() } }
                }
                if (version == modelVersion && session == null && !sending && !localModel) {
                    preferredId = saved
                    modelId = defaultModel?.id
                }
            }
        }
        restoreDraft()
        prefs.edit().putString(key, id).apply()
        refresh()
    }
    private fun resetSelection(id: String?) {
        undoPreview = null
        points.clear()
        staleProjects.clear()
        pendingPoint = null
        pointJump = null
        pointPreview = null
        canRewind = emptySet()
        importVersion++
        pendingImages = 0
        tab = "chat"; notice = ""; running = false
        session = id; cursor = 0; turn = ""
        order.clear(); turns.clear(); budget.reset()
        projects.clear()
        projects[scope.project] = "edit"
        preferences = AgentPreferences()
        localModel = false
        localTools = false
        defaultTools = readDefaultTools()
        tools.clear(); tools.addAll(defaultTools)
        modelId = if (id == null) defaultModel?.id else null
    }
    fun refresh() {
        poll?.cancel()
        val id = session ?: return
        if (!active) return
        poll = launch {
            while (active && session == id) {
                val version = permissionsVersion
                val page = try { call("agent.events", JSONObject().put("session", id).put("after", cursor)) }
                catch (e: HostError) {
                    if (e.code !in setOf("unavailable","invalid_request")) throw e
                    notice = e.localizedMessage.orEmpty(); delay(2000); continue
                }
                if (version != permissionsVersion) continue
                readSettings(page)
                owner = page.optString("imageOwner", scope.project)
                val grants = page.getJSONObject("projects")
                projects.clear(); grants.keys().forEach { projects[it] = grants.getString(it) }
                turn = page.getString("turn"); running = page.getString("state") in setOf("queued","running")
                val events = page.getJSONArray("items")
                var replay = false
                for (i in 0 until events.length()) {
                    val event = events.getJSONObject(i)
                    val nonce = event.getString("turn")
                    val data = event.getJSONObject("data")
                    val kind = event.getString("kind")
                    if (kind == "permissions") continue
                    if (kind == "chat_point") {
                        points.add(data.put("turn", nonce).put("event", event.getLong("id")))
                        continue
                    }
                    if (kind == "point_removed") {
                        points.removeAll { it.getString("point") == data.getString("point") }
                        continue
                    }
                    if (kind == "directory_changed") {
                        val project = data.getString("project")
                        if (project !in staleProjects) staleProjects.add(project)
                        continue
                    }
                    if (kind == "rewound") {
                        // Another window may already have displayed the removed suffix.
                        if (cursor != 0L && (nonce != order.lastOrNull().orEmpty() || cursor >= data.optLong("cutoff", Long.MAX_VALUE))) {
                            points.clear(); staleProjects.clear(); rewindVersion++
                            order.clear(); turns.clear(); budget.reset(); cursor = 0; replay = true
                            break
                        }
                        continue
                    }
                    val entry = turns.getOrPut(nonce) { order.add(nonce); AgentTranscriptTurn(nonce) }
                    entry.accept(kind, data, event.getLong("timeMs"))
                    budget.accept(kind, data)
                }
                if (replay) continue
                cursor = page.getLong("cursor")
                if (!page.getBoolean("more")) {
                    pendingPoint?.let { target ->
                        pendingPoint = null
                        if (points.any { it.getString("point") == target }) pointJump = target
                        else notice = activity.getString(R.string.agent_point_missing)
                    }
                    canRewind = emptySet()
                    if (!running) {
                        if (scope.nativePanel && page.getString("state") != "interrupted") updateRewindMarkers()
                        if (!scope.nativePanel) break
                        delay(2500)
                        continue
                    }
                    delay(350)
                }
            }
        }
    }
    fun send(task: String = text.trim().ifEmpty { if (photos.isEmpty()) "" else activity.getString(R.string.agent_inspect_image) },
             resume: String? = null) {
        val selected = model ?: return
        if (configuring || undoBusy || imageBusy || incompatibleImages || sending || running || task.isBlank() || resume != null && turn != resume) return
        val create = session == null
        val id = session ?: UUID.randomUUID().toString()
        val nonce = resume ?: UUID.randomUUID().toString()
        val input = JSONObject().put("session", id).put("turn", nonce).put("task", task)
        if (resume != null) input.put("resume", true)
        else AgentAttachments.put(input, photos)
        if (scope.nativePanel) {
            if (create) input.put("effort", effort).put("binding", selected.binding()).put("selection", JSONArray(selection))
            else input.put("settingsVersion", preferences.version)
        }
        if (create) input.put("profile", selected.id).put("tools", JSONArray(if (selected.tools) selection else emptyList()))
            .put("projects", JSONObject(projects.toMap()))
        sending = true
        launch {
            try {
                call(if (create) "agent.start" else "agent.send", input)
                if (resume == null) {
                    prefs.edit().remove(draftKey()).putString(key, id).apply()
                    text = ""
                    photos.clear()
                }
                session = id; turn = nonce; running = true; notice = ""
                refresh()
            } finally { sending = false }
        }
    }
    fun stop() { val args = JSONObject().put("session",session).put("turn",turn); launch { call("agent.cancel",args); refresh() } }
    fun permissions() {
        val id = session ?: return
        val args = JSONObject().put("session",id).put("projects",JSONObject(projects.toMap())).put("settingsVersion", preferences.version)
        permissionsVersion++
        launch {
            permissionLock.lock()
            try { call("agent.configure",args) } finally { permissionLock.unlock(); refresh() }
        }
    }
    fun catalog() {
        if (loadingTools) return
        loadingTools = true
        toolCatalogError = null
        toolNames = emptyMap()
        launch {
            try {
            val names = allowed.associateWith { it }.toMutableMap()
            allowed.filter(DartAgentTools::provided).forEach { names[it] = it.substringAfterLast(':') }
            if (scope.nativePanel) {
                (selection + defaultTools).filter(DartAgentTools::provided).forEach { names[it] = it + " · " + activity.getString(R.string.agent_offline) }
                val items = call("agent.catalog",JSONObject()).getJSONArray("items")
                for (i in 0 until items.length()) {
                    val d = items.getJSONObject(i)
                    if (d.optString("project") in projects) names[d.getString("id")] = listOf("name","version","provider").joinToString(" · ") { d.optString(it) }
                }
            }
                toolNames = names
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (failure: Exception) {
                toolCatalogError = failure.localizedMessage ?: activity.getString(R.string.resource_unavailable)
            } finally {
                loadingTools = false
            }
        }
    }
    fun browse(more: Boolean = false, checkpoints: Boolean = more && pointHistory) {
        tab = "history"
        historyJob?.cancel()
        pointHistory = scope.nativePanel && checkpoints
        if (!pointHistory) {
            projectFilter = ""
            sessionFilter = ""
            sessionLabel = ""
        }
        if (!more) { history.clear(); next = 0L }
        val args = JSONObject().put("before", if (more) next else Long.MAX_VALUE)
        if (pointHistory) args.put("project", projectFilter).put("session", sessionFilter)
        historyJob = launch {
            historyLoading = true
            try {
                val page = call(if (pointHistory) "agent.points" else "agent.history", args)
                val rows = page.getJSONArray("items")
                for (i in 0 until rows.length()) history.add(rows.getJSONObject(i))
                next = page.getLong("next")
            } finally { if (currentCoroutineContext().isActive) historyLoading = false }
        }
    }
    fun delete(id: String) { launch { call("agent.delete",JSONObject().put("session",id)); if (session == id) select(null); browse() } }
    fun archive(id: String?, flags: Map<String, Boolean>, uri: Uri) {
        launch {
            val result = call(if (id == null) "agent.importArchive" else "agent.exportArchive",
                JSONObject(flags).put("session",id).put("uri",uri.toString()))
            if (id == null) select(result.getString("session")) else notice = activity.getString(R.string.agent_exported, result.getLong("cutoffEvent"))
        }
    }
    fun removeImage(photo: AgentAttachment) {
        if (sending || undoBusy || !photos.remove(photo)) return
        AgentImages.file(activity, owner, photo.id).delete()
        saveDraft()
    }

    fun attach(uri: Uri?, permission: Any? = null) {
        if (model?.images != true || sending || undoBusy) return
        val version = importVersion
        val project = owner
        pendingImages++
        launch {
            imageLock.lock()
            var imported: AgentAttachment? = null
            try {
                if (version != importVersion) return@launch
                withContext(Dispatchers.IO) {
                    imported = if (uri != null) AgentAttachment(AgentImages.importUri(activity, project, uri))
                    else {
                        val frame = (activity as HomeActivity).currentAgentFrame(scope.project)
                        AgentAttachment(AgentImages.keepFrame(activity, project, File(frame["file"] as String)),
                            (frame["background"] as? String).orEmpty())
                    }
                }
                if (version == importVersion && project == owner) {
                    photos.add(requireNotNull(imported))
                    imported = null
                    saveDraft()
                }
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (error: Exception) {
                if (version == importVersion) notice = error.localizedMessage ?: activity.getString(R.string.agent_image_invalid)
            } finally {
                imageLock.unlock()
                if (version == importVersion) pendingImages--
                imported?.let { AgentImages.file(activity, project, it.id).delete() }
                if (android.os.Build.VERSION.SDK_INT >= 28) java.lang.ref.Reference.reachabilityFence(permission)
            }
        }
    }
}
