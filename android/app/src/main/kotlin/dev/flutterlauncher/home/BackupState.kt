package dev.flutterlauncher.home

import android.app.Application
import android.net.Uri
import android.os.Bundle
import androidx.compose.runtime.*
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.*
import java.util.UUID
import java.util.concurrent.Executors

internal data class BackupGroup(val id: String, val title: String, val installed: Boolean, val count: Int)
internal data class BackupPage(val title: String, val installed: Boolean, val points: List<Map<String, Any?>>,
    val profileName: String?, val usage: Map<String, Any>?)
internal class BackupState(private val app: Application) : AndroidViewModel(app) {
    private val service = ProjectBackups(app)
    private var project: String? = null
    private var profile: String? = null
    var point: String? = null
    var request by mutableStateOf<String?>(null)
        private set
    private var source: Uri? = null
    var groups by mutableStateOf(emptyList<BackupGroup>())
        private set
    var page by mutableStateOf<BackupPage?>(null)
        private set
    var review by mutableStateOf<ProjectBackups.Review?>(null)
        private set
    var notice by mutableStateOf("")
        private set
    var busy by mutableStateOf(false)
        private set
    var restored by mutableStateOf(false)
        private set
    private var initialized = false

    fun start(id: String?, profileId: String?, saved: Bundle?) {
        if (initialized) return
        initialized = true
        project = id
        profile = profileId
        point = saved?.getString("selected")
        source = saved?.getString("source")?.let(Uri::parse)
        request = saved?.getString("request")
        if (request == null) reload() else prepare()
    }
    fun save(out: Bundle) {
        out.putString("selected", point)
        out.putString("request", request)
        out.putString("source", source?.toString())
    }

    private fun <T> work(progress: Int, job: () -> T, done: (T) -> Unit) {
        if (busy) return
        busy = true
        notice = app.getString(progress)
        viewModelScope.launch {
            try {
                val result = withContext(worker) { job() }
                busy = false
                notice = ""
                done(result)
            } catch (cancel: CancellationException) { throw cancel }
            catch (error: Exception) {
                android.util.Log.w("Backups", "Backup operation failed", error)
                busy = false
                notice = if (HostError.storageFull(error)) app.getString(R.string.ui_storage_is_full_free_some_space_and)
                    else app.getString(R.string.operation_error, error.localizedMessage ?: error.javaClass.simpleName)
            }
        }
    }
    fun reload(message: String = "") {
        val id = project
        if (id == null) work(R.string.ui_loading_backups, {
            service.recover()
            val installed = ShellProjects(app).list().associate { it.id() to it.name() }.toMutableMap()
            val records = mutableListOf(BackupGroup(ProfileStore.BUILTIN, app.getString(R.string.ui_built_in_portrait_desktop), true, service.list(ProfileStore.BUILTIN).size))
            installed.forEach { (id, name) -> records += BackupGroup(id, name, true, service.list(id).size) }
            for (old in service.archivedProjects(records.map { it.id }.toSet())) {
                val points = service.list(old)
                if (points.isNotEmpty()) records += BackupGroup(old, points.first()["name"].toString(), false, points.size)
            }
            records
        }) { groups = it; notice = message }
        else work(R.string.ui_loading_restore_points, {
            service.recover()
            val projects = ShellProjects(app)
            val points = service.list(id)
            val installed = id == ProfileStore.BUILTIN || projects.installed(id)
            val title = when { id == ProfileStore.BUILTIN -> app.getString(R.string.ui_built_in_portrait_desktop)
                installed -> projects.get(id).name()
                else -> (points.firstOrNull()?.get("name") ?: id).toString() + app.getString(R.string.ui_removed_suffix) }
            val profileId = profile
            val profileName = profileId?.takeIf { installed }?.let { key -> ProfileStore(app).use { db -> db.forProject(id).find { it.id() == key }?.displayName(app) } }
            val usage = if (profileId != null && profileName != null) StorageUsage(app, profileId, id).inspect(null) else null
            BackupPage(title, installed, points, profileName, usage)
        }) { page = it; notice = message }
    }

    fun clear() {
        val id = requireNotNull(project)
        val key = requireNotNull(profile)
        work(R.string.ui_clearing_cache, {
            ProfileStore(app).use {
                if (ProfileStore.requireLive(it.readableDatabase, key) != id) throw HostError("invalid_scope", app.getString(R.string.ui_profile_changed))
            }
            StorageUsage(app, key, id).clear()
        }) { reload(app.getString(R.string.ui_freed) + it["freedBytes"] + app.getString(R.string.ui_bytes)) }
    }

    fun create(personal: Boolean, include: List<Boolean>) {
        val options = BackupProfiles.Options(personal, personal || include[0], personal || include[1], personal || include[2])
        work(R.string.ui_saving_source_and_profile_snapshot, { service.create(requireNotNull(project), options, personal || include[3]) }) {
            reload(app.getString(R.string.ui_saved) + it["id"])
        }
    }
    fun createBuiltinFormal() = work(R.string.ui_saving_source_and_profile_snapshot,
        { service.createBuiltinFormal() }) { reload(app.getString(R.string.ui_saved) + it["id"]) }
    fun export(uri: Uri) {
        val id = point ?: return
        work(R.string.ui_exporting_restore_point, { service.export(requireNotNull(project), id, uri) }) { point = null; reload(app.getString(R.string.ui_backup_exported)) }
    }
    fun inspect(id: String?, uri: Uri?) {
        if (busy) return
        point = id
        source = uri
        request = UUID.randomUUID().toString()
        prepare()
    }
    fun prepare() {
        val id = request ?: return
        work(R.string.ui_verifying_backup_source_and_capabilities, {
            service.recover()
            if (ShellProjects(app).installed(id) || service.restoredBuiltinProfile(id)) null else service.prepare(id, project, point, source)
        }) { draft ->
            if (draft == null) { reset(); restored = true; reload(app.getString(R.string.ui_restored_project) + id) }
            else review = draft
        }
    }
    fun commit() {
        val id = request ?: return
        if (review == null) return
        work(R.string.ui_restoring_profile, {
            service.commit(id)
        }) {
            reset()
            restored = true
            reload(app.getString(R.string.ui_restored) + it["name"] + " · " + it["project"])
        }
    }
    fun cancel() {
        val id = request ?: return
        work(R.string.ui_closing_review, { service.discard(id) }) { reset(); reload() }
    }
    private fun reset() { request = null; source = null; point = null; review = null }
    override fun onCleared() {
        request?.let { id -> executor.execute { try { service.discard(id) } catch (e: Exception) {
            android.util.Log.w("Backups", app.getString(R.string.ui_could_not_clean_up_restore_staging), e)
        } } }
    }
    companion object {
        private val executor = Executors.newSingleThreadExecutor()
        private val worker = executor.asCoroutineDispatcher()
    }
}
