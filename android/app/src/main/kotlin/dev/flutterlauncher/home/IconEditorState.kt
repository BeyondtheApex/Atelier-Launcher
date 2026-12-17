package dev.flutterlauncher.home

import android.app.Application
import android.content.pm.LauncherApps
import androidx.compose.runtime.*
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.*
import androidx.core.graphics.drawable.toBitmap
import org.json.JSONObject

internal data class IconEntry(val set: String, val pkg: String, val revision: String = "")
internal data class IconDraft(val entry: IconEntry, val json: String, val revision: String)
internal data class IconLibrary(val sources: Map<String, String>, val rules: Map<String, String>, val entries: List<IconEntry>)

internal class IconEditorState(private val app: Application) : AndroidViewModel(app) {
    val form = IconForm()
    private lateinit var project: String
    private lateinit var profile: String
    var library by mutableStateOf(IconLibrary(emptyMap(), emptyMap(), emptyList()))
        private set
    var apps by mutableStateOf(emptyMap<String, String>())
        private set
    var subtitle by mutableStateOf("")
        private set
    var notice by mutableStateOf("")
    var busy by mutableStateOf(false)
        private set
    private var loading: Job? = null

    fun start(project: String, profile: String) {
        this.project = project
        this.profile = profile
    }

    @Suppress("UNCHECKED_CAST")
    private fun call(op: String, fields: Map<String, Any> = emptyMap()) =
        IconSets.invoke(app, project, profile, "iconSets." + op, fields) as Map<String, Any>

    fun refresh() {
        loading?.cancel()
        loading = viewModelScope.launch {
            try {
                val (title, data) = withContext(Dispatchers.IO) {
                    val projectName = if (project == ProfileStore.BUILTIN) app.getString(R.string.ui_built_in_portrait_desktop)
                        else ShellProjects(app).get(project).name()
                    val name = ProfileStore(app).use { db -> db.forProject(project).find { it.id() == profile }?.displayName(app) }
                    listOfNotNull(projectName, name).joinToString(" / ") to readLibrary()
                }
                subtitle = title
                library = data
            } catch (cancel: CancellationException) { throw cancel }
            catch (e: Exception) { notice = e.localizedMessage.orEmpty() }
        }
    }

    @Suppress("UNCHECKED_CAST")
    private suspend fun readLibrary(): IconLibrary {
        val result = call("sources")
        val sources = (result.getValue("sources") as List<Map<String, String>>).associate { it.getValue("id") to it.getValue("label") }
        val rules = (result.getValue("rules") as List<Map<String, String>>).associate { it.getValue("source") to it.getValue("fallback") }
        val entries = ProfileStore(app).use { store ->
            val sets = IconSets(store, profile)
            buildList {
                for (key in sources.keys.filter { it.startsWith("set:") }) {
                    currentCoroutineContext().ensureActive()
                    val set = key.removePrefix("set:")
                    sets.revisions(set).toSortedMap().forEach { (pkg, revision) -> add(IconEntry(set, pkg, revision)) }
                }
            }
        }
        return IconLibrary(sources, rules, entries)
    }

    fun label(id: String) = if (id.startsWith("apk:")) (library.sources[id] ?: id) + " · " + id.removePrefix("apk:")
        else library.sources[id] ?: id

    fun chooseApps(done: () -> Unit) = operation({
        val launcher = app.getSystemService(LauncherApps::class.java)
        launcher.profiles.flatMap { launcher.getActivityList(null, it) }.associate {
            val pkg = it.componentName.packageName
            (it.label.toString() + " · " + pkg) to pkg
        }.toSortedMap()
    }) { apps = it; done() }

    suspend fun thumbnail(entry: IconEntry) = withContext(Dispatchers.IO) {
        val record = call("get", mapOf("set" to entry.set, "package" to entry.pkg))
        (record["artwork"] as? Map<*, *>)?.let { VectorArtwork.parse(it).toBitmap(72, 72) }
    }

    fun read(entry: IconEntry, ready: (IconDraft) -> Unit) = operation({
        val result = call("get", mapOf("set" to entry.set, "package" to entry.pkg))
        val artwork = result["artwork"] as? Map<*, *> ?: error(app.getString(R.string.icons_modify))
        IconDraft(entry, JSONObject(artwork).toString(2), result.getValue("revision") as String)
    }, ready)

    fun change(op: String, args: Map<String, Any>, done: () -> Unit) =
        operation({ call(op, args) }) { refresh(); done() }

    private fun <T> operation(work: () -> T, done: (T) -> Unit) {
        if (busy) return
        busy = true
        notice = ""
        viewModelScope.launch {
            try { done(withContext(Dispatchers.IO) { work() }) }
            catch (cancel: CancellationException) { throw cancel }
            catch (e: Exception) { notice = e.localizedMessage.orEmpty() }
            finally { busy = false }
        }
    }
}
