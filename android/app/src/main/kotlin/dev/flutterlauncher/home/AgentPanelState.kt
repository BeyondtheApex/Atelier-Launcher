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
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.Locale
import java.util.UUID

internal class AgentPanelState(private val activity: Activity, val scope: AgentOverlay.Scope) {
    private val lifetime = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val prefs = activity.getSharedPreferences("agent-panels", 0)
    private val key = if (scope.nativePanel) "native-session" else scope.project + "/" + scope.mode + "/" + scope.tools.hashCode()
    val allowed = if (scope.nativePanel) HostOperations.get(activity).agentTools + AgentHostTools.panelTools else scope.tools
    var models by mutableStateOf(emptyList<ModelStore.Profile>())
    var modelId by mutableStateOf<String?>(null)
    val model get() = models.find { it.id == modelId }
    val projects = mutableStateMapOf(scope.project to if (scope.project == ProfileStore.BUILTIN) "read" else "edit")
    val tools = mutableStateListOf<String>().apply { addAll(scope.tools) }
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
    var imageBusy by mutableStateOf(false)
    val editor = TextFieldState()
    var text: String
        get() = editor.text.toString()
        set(value) { editor.setTextAndPlaceCursorAtEnd(value) }
    var image by mutableStateOf("")
    var background by mutableStateOf("")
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
        image = saved?.optString("image").orEmpty()
        background = saved?.optString("background").orEmpty()
        owner = saved?.optString("owner", scope.project) ?: scope.project
    }
    fun saveDraft() {
        val edit = prefs.edit()
        if (text.isBlank() && image.isEmpty()) edit.remove(draftKey())
        else edit.putString(draftKey(), JSONObject().put("text",text).put("image",image).put("background",background).put("owner",owner).toString())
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
            val data = withContext(Dispatchers.IO) {
                ModelStore(activity).use { it.profiles() } to buildMap {
                    put(ProfileStore.BUILTIN,activity.getString(R.string.ui_built_in_portrait_desktop))
                    putAll(ProjectMetadata.publishedNames(activity))
                    ShellProjects(activity).list().forEach { put(it.id(),it.name()) }
                }
            }
            models = data.first
            projectNames = data.second
            title = activity.getString(R.string.project_mode, projectNames[scope.project] ?: scope.project, scope.modeLabel(activity))
            if (session == null && model == null) modelId = models.firstOrNull()?.id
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
        if (sending) return
        saveDraft()
        resetSelection(id)
        restoreDraft()
        prefs.edit().putString(key, id).apply()
        refresh()
    }
    private fun resetSelection(id: String?) {
        importVersion++
        imageBusy = false
        tab = "chat"; notice = ""; running = false
        session = id; cursor = 0; turn = ""
        order.clear(); turns.clear(); budget.reset()
        projects.clear()
        projects[scope.project] = if (scope.project == ProfileStore.BUILTIN) "read" else "edit"
        tools.clear(); tools.addAll(scope.tools)
        modelId = models.firstOrNull()?.id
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
                modelId = page.getString("profile")
                owner = page.optString("imageOwner", scope.project)
                val grants = page.getJSONObject("projects")
                projects.clear(); grants.keys().forEach { projects[it] = grants.getString(it) }
                tools.clear(); tools.addAll(AgentStore.strings(page.getJSONArray("tools")))
                turn = page.getString("turn"); running = page.getString("state") in setOf("queued","running")
                val events = page.getJSONArray("items")
                for (i in 0 until events.length()) {
                    val event = events.getJSONObject(i)
                    val nonce = event.getString("turn")
                    val data = event.getJSONObject("data")
                    val kind = event.getString("kind")
                    if (kind == "permissions") continue
                    val entry = turns.getOrPut(nonce) { order.add(nonce); AgentTranscriptTurn(nonce) }
                    entry.accept(kind, data, event.getLong("timeMs"))
                    budget.accept(kind, data)
                }
                cursor = page.getLong("cursor")
                if (!page.getBoolean("more")) { if (!running) break; delay(350) }
            }
        }
    }
    fun send(task: String = text.trim().ifEmpty { if (image.isEmpty()) "" else activity.getString(R.string.agent_inspect_image) },
             resume: String? = null) {
        val selected = model ?: return
        if (imageBusy || sending || running || task.isBlank() || resume != null && turn != resume) return
        val create = session == null
        val id = session ?: UUID.randomUUID().toString()
        val nonce = resume ?: UUID.randomUUID().toString()
        val input = JSONObject().put("session", id).put("turn", nonce).put("task", task)
        if (resume != null) input.put("resume", true)
        else if (image.isNotEmpty() && selected.images) input.put("image", image).put("background", background)
        if (create) input.put("profile", selected.id).put("tools", JSONArray(if (selected.tools) tools.toList() else emptyList()))
            .put("projects", JSONObject(projects.toMap()))
        sending = true
        launch {
            try {
                call(if (create) "agent.start" else "agent.send", input)
                prefs.edit().remove(draftKey()).putString(key, id).apply()
                session = id; turn = nonce; running = true; text = ""; image = ""; background = ""; notice = ""
                refresh()
            } finally { sending = false }
        }
    }
    fun stop() { val args = JSONObject().put("session",session).put("turn",turn); launch { call("agent.cancel",args); refresh() } }
    fun permissions() {
        val id = session ?: return
        val args = JSONObject().put("session",id).put("projects",JSONObject(projects.toMap())).put("tools",JSONArray(tools.toList()))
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
            val names = allowed.filter { it in HostOperations.get(activity).agentTools }.associateWith { it }.toMutableMap()
            if (scope.nativePanel) AgentHostTools.panelTools.forEach { names[it] = it }
            allowed.filter(DartAgentTools::provided).forEach { names[it] = it.substringAfterLast(':') }
            if (scope.nativePanel) {
                tools.filter(DartAgentTools::provided).forEach { names[it] = it + " · " + activity.getString(R.string.agent_offline) }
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
    fun browse(more: Boolean = false) {
        tab = "history"
        historyJob?.cancel()
        historyJob = launch {
            val page = call("agent.history",JSONObject().put("before", if (more) next else Long.MAX_VALUE))
            if (!more) history.clear()
            val rows = page.getJSONArray("items")
            for (i in 0 until rows.length()) history.add(rows.getJSONObject(i))
            next = page.getLong("next")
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
    fun removeImage() {
        importVersion++
        if (image.isNotEmpty()) AgentImages.file(activity,owner,image).delete()
        image = ""; background = ""; imageBusy = false; saveDraft()
    }
    fun attach(uri: Uri?, permission: Any? = null) {
        if (model?.images != true || sending) return
        val version = ++importVersion
        val project = owner
        imageBusy = true
        launch {
            try {
                val (id, bg) = withContext(Dispatchers.IO) {
                    try {
                        if (uri != null) AgentImages.importUri(activity,project,uri) to ""
                        else {
                            val frame = (activity as HomeActivity).currentAgentFrame(scope.project)
                            AgentImages.keepFrame(activity,project,File(frame["file"] as String)) to (frame["background"] as? String).orEmpty()
                        }
                    } finally { if (android.os.Build.VERSION.SDK_INT >= 28) java.lang.ref.Reference.reachabilityFence(permission) }
                }
                if (version != importVersion || model?.images != true) AgentImages.file(activity,project,id).delete()
                else { removeImage(); image = id; background = bg; saveDraft() }
            } finally { if (version == importVersion) imageBusy = false }
        }
    }
}
