package dev.atelier.launcher

import android.app.ActivityManager
import android.app.Application
import android.content.Context
import androidx.compose.runtime.*
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.*
import java.nio.file.Files

internal data class ProjectPreview(val jit: Boolean, val slot: String, val status: Int, val task: ActivityManager.AppTask)
internal data class ProjectItem(val id: String, val name: String, val source: ShellProjects.Project?, val profiles: Int, val files: Long,
    val jit: Boolean, val builds: List<ProjectCompiler.Build>, val previews: List<ProjectPreview>, val declarations: Int?,
    val published: DesktopDeployment.Version? = null, val targets: Set<String> = emptySet(), val repository: Boolean = false,
    val commonName: String? = null, val themeName: String? = source?.themeName) {
    val title get() = themeName ?: name
    val subtitle get() = name.takeIf { it != title }
}
internal data class ProjectLibrary(val items: List<ProjectItem>, val damaged: List<String>, val current: DesktopDeployment.Version,
    val previous: DesktopDeployment.Version?, val history: List<BuildJobs.HistoryEntry>,
    val wallpaper: DesktopDeployment.Version?, val previousWallpaper: DesktopDeployment.Version?)
internal class ProjectsState(private val app: Application) : AndroidViewModel(app) {
    private val projects = ShellProjects(app)
    private val mode = app.getSharedPreferences("project-launch-mode", Context.MODE_PRIVATE)
    var library by mutableStateOf<ProjectLibrary?>(null)
        private set
    var refreshCount by mutableIntStateOf(0)
        private set
    var notice by mutableStateOf("")
        private set
    var runnerProblem by mutableStateOf<Int?>(null)
        private set
    var busy by mutableStateOf(false)
        private set
    var openedTask by mutableStateOf<Pair<String, String>?>(null)
    var openedProject by mutableStateOf<String?>(null)
    private var initialized = false

    fun refresh(selected: String?, message: String = "", operation: (() -> String)? = null) {
        if (busy) return
        busy = true
        notice = message
        if (operation != null) runnerProblem = null
        viewModelScope.launch {
            try {
                val result = withContext(Dispatchers.IO) {
                    if (!initialized) {
                        ProjectRemoval.recover(app)
                        CommonProfiles.ensureForHome(app)
                        initialized = true
                    }
                    var problem: Int? = null
                    val outcome = try { operation?.invoke().orEmpty() }
                        catch (cancel: CancellationException) { throw cancel }
                        catch (e: Exception) {
                            problem = runnerStatusResource(e)
                            app.getString(R.string.operation_error, e.localizedMessage)
                        }
                    Triple(inspect(selected), outcome, problem)
                }
                library = result.first
                refreshCount++
                notice = result.second
                runnerProblem = result.third
            } catch (cancel: CancellationException) { throw cancel }
            catch (failure: Exception) {
                android.util.Log.e("ProjectsState", "Cannot read project library", failure)
                runnerProblem = runnerStatusResource(failure)
                notice = app.getString(R.string.project_load_error, failure.localizedMessage ?: failure.javaClass.simpleName)
            }
            finally { busy = false }
        }
    }

    private fun inspect(selected: String?): ProjectLibrary {
        val records = projects.list()
        val compiler = ProjectCompiler(app)
        val items = mutableListOf<ProjectItem>()
        ProfileStore(app).use { profiles ->
            val db = profiles.readableDatabase
            val current = DesktopDeployment.active(db)
            if (selected != null && (selected == ProfileStore.BUILTIN || records.any { it.id() == selected }))
                CommonProfiles.ensure(profiles, selected)
            val common = CommonProfiles.list(db).associate { it.id to it.name }
            val previous = DesktopDeployment.get(db, "previous")
            for (record in listOf(null) + records) {
                val id = record?.id() ?: ProfileStore.BUILTIN
                val name = record?.name() ?: app.getString(R.string.builtin_project_name)
                val count = profiles.forProject(id).size
                val files = record?.catalog?.getLong("files") ?: record?.directory()?.toPath()?.resolve("lib")?.let { root ->
                    if (Files.isDirectory(root)) Files.walk(root).use { entries -> entries.filter { Files.isRegularFile(it) }.count() } else 0L
                } ?: 0L
                val builds = if (record == null || id != selected) emptyList() else compiler.compatibleBuilds(record).use { it.iterator().asSequence().toList() }
                // A build can hold the Runner draft lock for minutes. The optional count can wait.
                val caps = if (id != selected || BuildJobs.get(app).hasPending(id)) null else try {
                    if (record == null) ShellCapabilities.builtin(app).sources().size
                    else DraftTransfer(app, id).capabilities().sources().size
                } catch (_: java.io.IOException) { null } catch (_: HostError) { null }
                val previews = if (record == null || id != selected) emptyList() else listOf(true, false).flatMap { jit ->
                    PreviewTask.matching(app, jit, id).map { preview(it, jit) }
                }
                val targets = if (record == null) setOf(OutputTargets.HOME, OutputTargets.PAPER) else runCatching {
                    PreviewLayers.targets(app, id, null).keys().asSequence().toSet()
                }.getOrDefault(emptySet())
                items += ProjectItem(id, name, record, count, files, record != null && mode.getBoolean(id, true), builds, previews, caps,
                    targets = targets, commonName = common[CommonProfiles.find(db, id)], repository = record != null && ProjectGit(app, id).exists,
                    themeName = if (record == null) app.getString(R.string.folio_wallpaper) else record.themeName)
            }
            for (version in listOfNotNull(current, previous)) {
                val id = version.project()
                if (items.any { it.id == id }) continue
                val saved = profiles.forProject(id)
                val name = saved.firstOrNull { it.id() == version.profile() }?.displayName(app) ?: id
                items += ProjectItem(id, name, null, saved.size, 0, false, emptyList(), emptyList(), null, version)
            }
            val history = if (selected == null || selected == ProfileStore.BUILTIN) emptyList() else BuildJobs.get(app).history(selected)
            return ProjectLibrary(items, projects.damagedProjects(records), current, previous, history,
                DesktopDeployment.get(db, WallpaperDeployment.ACTIVE), DesktopDeployment.get(db, WallpaperDeployment.PREVIOUS))
        }
    }
    private fun preview(task: ActivityManager.AppTask, jit: Boolean): ProjectPreview {
        val slot = PreviewTask.slot(task)
        val status = when {
            PreviewTask.pid(app, slot) == 0 -> R.string.preview_reclaimed
            jit && task.taskInfo?.topActivity?.className?.endsWith("PreparationActivity") == true -> R.string.ui_preparing_jit_preview
            PreviewTask.foreground(app, slot) -> R.string.preview_foreground
            else -> R.string.preview_background
        }
        return ProjectPreview(jit, slot, status, task)
    }
    fun stop(preview: ProjectPreview) = refresh(null, operation = {
        PreviewTask.stop(app, preview.jit, preview.task)
        ""
    })
    fun selectMode(id: String, jit: Boolean) {
        mode.edit().putBoolean(id, jit).apply()
        refresh(id)
    }
    fun create(selected: String?, source: String?, name: String) {
        if (busy) return
        refresh(selected, app.getString(R.string.ui_saving_project)) {
            val saved = projects.createWorkspace(name, source)
            viewModelScope.launch(Dispatchers.Main) { openedProject = saved.id() }
            app.getString(R.string.ui_saved) + saved.name()
        }
    }
    fun build(id: String, mode: String) {
        refresh(id, app.getString(R.string.ui_submitting_build)) {
            val task = BuildJobs.get(app).start(id, java.util.UUID.randomUUID().toString(), mode, null, null)["task"] as String
            viewModelScope.launch(Dispatchers.Main) { openedTask = id to task }
            ""
        }
    }
}
