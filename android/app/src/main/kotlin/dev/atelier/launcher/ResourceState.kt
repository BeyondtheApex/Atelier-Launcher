package dev.atelier.launcher

import android.app.ActivityManager
import android.app.Application
import android.text.format.Formatter
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal enum class DiskGroup(val label: Int, val note: Int, val icon: Int, val color: Int) {
    Source(R.string.workspace_source, R.string.workspace_source_note, R.drawable.studio_folder, R.color.workspace_source),
    Build(R.string.workspace_builds, R.string.workspace_builds_note, R.drawable.studio_box, R.color.workspace_build),
    Runtime(R.string.studio_apk, R.string.workspace_libraries_note, R.drawable.studio_layers, R.color.workspace_runtime),
    Media(R.string.resource_media, R.string.resource_media_note, R.drawable.studio_gallery, R.color.workspace_source),
    Database(R.string.resource_databases, R.string.database_files_note, R.drawable.studio_layers, R.color.management_accent),
    Reference(R.string.agent_reference_title, R.string.agent_reference_disk_note, R.drawable.studio_layers, R.color.management_accent),
    Cache(R.string.studio_cache_files, R.string.workspace_cache_note, R.drawable.studio_brush, R.color.workspace_cache),
    Fonts(R.string.workspace_font_library, R.string.workspace_font_note, R.drawable.studio_file, R.color.management_used),
    Other(R.string.workspace_other, R.string.workspace_other_note, R.drawable.studio_archive, R.color.workspace_other);

    companion object {
        private val journal = Regex("""no_backup/[^/]+\.sqlite(?:-(?:wal|shm|journal))?""")
        private fun String.under(root: String) = this == root || startsWith("$root/")

        fun forPath(key: String) = when {
            key.under("files/${FontLibrary.DIRECTORY}") -> Fonts
            key.under("APK") || key == "JNI" || key == "install" -> Runtime
            key.under("files/builds") || key.under("files/jit-builds") || key.under("files/formal-builds") || key.under("files/logs/builds") -> Build
            key.under("files/asset-objects") || key.under("files/wallpapers") || key.under("no_backup/agent-images") -> Media
            key.under("shared_prefs") || key.under("databases") || key.under("files/business-objects") || key.under("files/profile-databases") || journal.matches(key) -> Database
            key.under("cache/code-reference") || key.under("no_backup/code-reference") -> Reference
            key.under("cache") || key.under("code_cache") || key.startsWith("external-cache/") -> Cache
            key.under("files/projects") || key.under("runner/projects") || key.under("local/projects") -> Source
            else -> Other
        }
    }
}

internal data class PreviewEntry(val slot: String, val project: String?, val name: String, val task: ActivityManager.AppTask, val bytes: Long, val icon: android.graphics.Bitmap?)
internal data class ResourceState(
    val sample: ResourceSnapshot? = null,
    val previous: ResourceSnapshot? = null,
    val previews: List<PreviewEntry> = emptyList(),
    val history: List<Long> = emptyList(),
    val busy: Boolean = false,
    val runner: RunnerSample? = null,
    val message: String = ""
)

internal class ResourceModel(private val app: Application) : AndroidViewModel(app) {
    private val mutable = MutableStateFlow(ResourceState())
    val state = mutable.asStateFlow()

    fun refresh() = update { "" }
    fun clear() = update {
        val runner = if (mutable.value.runner?.resources != null) sampleRunner(app, clear = true) else null
        val runnerBytes = runner?.resources?.removedSourceBytes ?: 0L
        val summary = app.getString(R.string.resource_freed, Formatter.formatFileSize(app, runnerBytes.coerceAtLeast(0)))
        when {
            runnerBytes < 0 -> summary + "\n" + app.getString(R.string.runner_disk_unavailable)
            runner != null && runner.resources == null -> summary + "\n" + app.getString(runner.status)
            else -> summary
        }
    }
    fun stop(entry: PreviewEntry) = update {
        PreviewTask.stop(app, entry.slot.startsWith("jit"), entry.task)
        ""
    }

    private fun update(operation: suspend () -> String) {
        val old = mutable.value
        if (old.busy) return
        mutable.value = old.copy(busy = true, message = "")
        viewModelScope.launch {
            try {
                mutable.value = withContext(Dispatchers.IO) {
                    val message = operation()
                    val sample = ResourceSnapshot.sample(app)
                    val runner = sampleRunner(app)
                    if (!sample.includeWorkspace(runner.resources)) {
                        sample.unavailable += app.getString(R.string.runner_disk_unavailable)
                    }
                    val rows = runner.resources?.processes.orEmpty()
                    for (row in rows) {
                        sample.pss += row.pssKb
                        sample.memory.add(ResourceSnapshot.Memory(row.pid, row.parent, row.name, row.pssKb,
                            row.rssKb, row.privateKb, emptyMap()))
                    }
                    sample.memory.sortByDescending { it.pss }
                    val previews = app.getSystemService(ActivityManager::class.java).appTasks.mapNotNull { task ->
                        val slot = PreviewTask.slot(task)
                        if (slot.isEmpty()) return@mapNotNull null
                        val pid = PreviewTask.pid(app, slot)
                        if (pid == 0) return@mapNotNull null
                        val info = task.taskInfo ?: return@mapNotNull null
                        val project = ProfileStore(app).use { ShellOrigin.previewProject(info, it) }
                        val renderer = rows.firstOrNull { it.name == dev.flutterlauncher.contract.RunnerPeer.RUNNER + ":" + slot }
                        val pss = sample.memory.filter { it.pid == pid || it.parent == pid ||
                            renderer != null && (it.pid == renderer.pid || it.parent == renderer.pid) }.sumOf { it.pss }
                        val icon = project?.let { id -> ProfileStore(app).use { StudioSettings.art(it, id)?.bitmap() } }
                        PreviewEntry(slot, project, slot.uppercase() + " · " + (sample.owners[project] ?: slot), task, pss * 1024, icon)
                    }
                    ResourceState(sample, old.sample, previews, (old.history + sample.pss).takeLast(12), runner = runner, message = message)
                }
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (failure: Exception) {
                mutable.value = old.copy(busy = false, message = failure.localizedMessage ?: app.getString(R.string.ui_operation_failed))
            }
        }
    }
}
