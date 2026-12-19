package dev.flutterlauncher.home

import android.content.Intent
import android.os.Bundle
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.repeatOnLifecycle
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.CancellationException

class ManagerActivity : ComponentActivity() {
    private val model by lazy { ViewModelProvider(this)[ProjectsState::class.java] }
    private val selected get() = intent.getStringExtra("project")
    private val builds get() = intent.getBooleanExtra("builds", false)
    private lateinit var shell: WorkspaceWindow
    private var options by mutableStateOf<Pair<String, List<Pair<String, () -> Unit>>>?>(null)
    private var naming by mutableStateOf(false)
    private var replaceId: String? = null
    private var exportId: String? = null
    private val review = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        val replaced = replaceId != null
        replaceId = null
        if (result.resultCode == RESULT_OK) model.refresh(selected, operation = { getString(if (replaced) R.string.ui_project_source_replaced else R.string.ui_project_imported) })
    }
    private val archive = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri == null) replaceId = null else {
            val request = Intent(this, ProjectAccessActivity::class.java).setData(uri)
                .putExtra("review", java.util.UUID.randomUUID().toString()).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            replaceId?.let { request.putExtra("replace", it) }
            review.launch(request)
        }
    }
    private val export = registerForActivityResult(ActivityResultContracts.CreateDocument("application/zip")) { uri ->
        val id = exportId
        exportId = null
        if (uri != null && id != null) model.refresh(selected, getString(R.string.ui_exporting)) {
            ProjectDocument(id, true, null, null).write(applicationContext, uri)
            getString(R.string.ui_source_and_dependencies_exported)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        replaceId = savedInstanceState?.getString("replaceId")
        exportId = savedInstanceState?.getString("exportId")
        reading = savedInstanceState?.getString("reading")
        naming = savedInstanceState?.getBoolean("naming") == true
        shell = WorkspaceWindow(this) { Screen() }
        if (selected == null) {
            shell.subtitle(R.string.gallery_intro)
            shell.action(R.drawable.studio_computer, R.string.launcher_link_title, false) { go(LauncherLinkActivity::class.java) }
            shell.action(R.drawable.studio_plus, R.string.workspace_new, true) {
                choose(R.string.workspace_new, listOf(
                    action(R.string.ui_new_blank_project) { naming = true },
                    action(R.string.git_clone) { go(GitActivity::class.java) },
                    action(R.string.workspace_import) { pickArchive(null) }
                ))
            }
        }
        ManagerWindow.installShell(this, shell)
        if (selected == null) lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.RESUMED) {
                ProjectCreations.remoteChanges.collect { model.refresh(null) }
            }
        }
    }
    override fun onResume() {
        super.onResume()
        LauncherLinkService.keepConnected(this)
        model.refresh(selected)
    }
    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString("replaceId", replaceId)
        outState.putString("exportId", exportId)
        outState.putString("reading", reading)
        outState.putBoolean("naming", naming)
    }

    private fun go(screen: Class<*>, id: String? = selected, extra: (Intent) -> Unit = {}) {
        startActivity(Intent(this, screen).also { if (id != null) it.putExtra("project", id); extra(it) })
    }
    private fun pickArchive(id: String?) {
        if (model.busy) return
        replaceId = id
        archive.launch(arrayOf("application/zip"))
    }
    private fun choose(title: Int, rows: List<Pair<String, () -> Unit>>) { options = getString(title) to rows }
    private fun action(label: Int, run: () -> Unit) = getString(label) to run

    private fun chooseMode(item: ProjectItem, compile: Boolean) {
        val modes = resources.getStringArray(R.array.studio_preview_modes)
        choose(if (compile) R.string.workspace_compile else R.string.ui_preview_mode, modes.mapIndexed { i, label ->
            label to { if (compile) model.build(item.id, if (i == 0) "jit" else "aot") else model.selectMode(item.id, i == 0) }
        })
    }

    private fun selectBuild(item: ProjectItem, desktop: Boolean, exact: ProjectCompiler.Build? = null) {
        item.published?.let { CapabilityReviewDialog.reviewDesktopSwitch(this, it); return }
        if (item.source == null) { profile(item, null, true); return }
        if (exact != null) { start(item, exact, desktop); return }
        val eligible = item.builds.filter { !desktop || OutputTargets.build(it.receipt.parent).has(OutputTargets.HOME) }
        if (eligible.isEmpty()) {
            shell.confirm(WorkspaceConfirmation(getString(R.string.ui_aot_build_required), getString(R.string.ui_after_compiling_open_the_project_menu_to),
                R.string.ui_compile_aot, R.string.ui_cancel, { model.build(item.id, "aot") }, {}))
        } else if (eligible.size == 1) start(item, eligible.first(), desktop)
        else choose(R.string.ui_choose_previous_build, eligible.map { b -> ManagerWindow.timestamp(this, b.receipt.toFile().lastModified()) + " · " + b.id() to { start(item, b, desktop) } })
    }
    private fun start(item: ProjectItem, build: ProjectCompiler.Build?, desktop: Boolean, target: String? = null) {
        if (desktop) profile(item, build, true)
        else CapabilityReviewDialog.before(this, item.id, build?.id(), { profile(item, build, false, target) })
    }
    private fun profile(item: ProjectItem, build: ProjectCompiler.Build?, desktop: Boolean, target: String? = null) {
        val choices = ProfileStore(this).use { it.forProject(item.id) }
        val accept: (String?) -> Unit = { source ->
            if (desktop) {
                val id = source ?: if (item.source == null) DesktopDeployment.Version.builtin().profile()
                    else ProfileStore(this).use { DesktopDeployment.projectProfile(it.writableDatabase, item.source) }
                CapabilityReviewDialog.reviewDesktopSwitch(this, DesktopDeployment.Version(id, item.id, build?.id().orEmpty()))
            } else {
                val existing = PreviewTask.find(this, build == null, item.id)
                val launch = { model.refresh(selected, getString(R.string.ui_creating_preview_snapshot)) {
                    PreviewTask.replace(this, item.id, build?.id(), source, existing, output = target)
                    ""
                } }
                if (existing == null || PreviewTask.pid(this, PreviewTask.slot(existing)) == 0) launch()
                else if (existing.taskInfo?.id == taskId) android.widget.Toast.makeText(this, R.string.own_preview, android.widget.Toast.LENGTH_SHORT).show()
                else choose(R.string.ui_preview_already_open, buildList {
                    add(action(R.string.ui_continue_preview) { existing.moveToFront() })
                    if (shell.appearance?.origin?.preview != true) add(action(R.string.ui_replace_preview, launch))
                })
            }
        }
        if (choices.size <= 1) accept(choices.firstOrNull()?.id())
        else choose(if (desktop) R.string.ui_choose_desktop_profile else R.string.ui_choose_preview_profile, choices.map { it.label(this) to { accept(it.id()) } })
    }
    private fun launchDefault(item: ProjectItem) {
        if (item.source == null) naming = true
        else if (item.jit) start(item, null, false)
        else selectBuild(item, false)
    }

    private fun setStartup(entry: ProjectItem) {
        val source = entry.source ?: return selectBuild(entry, true)
        lifecycleScope.launch {
            try {
                // The gallery intentionally omits build receipts. Load only the chosen project.
                val ready = withContext(Dispatchers.IO) {
                    val builds = ProjectCompiler(applicationContext).compatibleBuilds(source).use { stream ->
                        stream.filter { OutputTargets.build(it.receipt.parent).has(OutputTargets.HOME) }
                            .iterator().asSequence().toList()
                    }
                    if (builds.isEmpty() && !PreviewLayers.targets(applicationContext, entry.id, null).has(OutputTargets.HOME))
                        null else entry.copy(builds = builds)
                }
                if (ready == null) android.widget.Toast.makeText(this@ManagerActivity, R.string.gallery_no_home, android.widget.Toast.LENGTH_LONG).show()
                else selectBuild(ready, true)
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { android.widget.Toast.makeText(this@ManagerActivity, R.string.ui_operation_failed, android.widget.Toast.LENGTH_LONG).show() }
        }
    }

    private fun quickActions(entry: ProjectItem): List<GalleryAction> = buildList {
        add(GalleryAction(R.drawable.studio_phone, R.string.ui_set_as_startup_desktop) { setStartup(entry) })
        if (entry.source != null) {
            add(GalleryAction(R.drawable.studio_play, R.string.studio_launch) {
                go(ManagerActivity::class.java, entry.id) { it.putExtra("launchPreview", true) }
            })
            add(GalleryAction(R.drawable.studio_terminal, R.string.ui_build_and_debug) {
                go(ManagerActivity::class.java, entry.id) { it.putExtra("builds", true) }
            })
            add(GalleryAction(R.drawable.studio_git, if (entry.repository) R.string.git_manage else R.string.git_init) {
                go(GitActivity::class.java, entry.id) { it.putExtra("name", entry.name) }
            })
        }
        add(GalleryAction(R.drawable.studio_gallery, R.string.render_gallery) {
            go(RenderGalleryActivity::class.java, entry.id) { it.putExtra("name", entry.name) }
        })
        add(GalleryAction(R.drawable.studio_file, R.string.gallery_readme) { reading = entry.id })
        add(GalleryAction(R.drawable.studio_info, R.string.gallery_details) { go(ManagerActivity::class.java, entry.id) })
    }

    private var reading by mutableStateOf<String?>(null)

    @Composable private fun Screen() {
        val data = model.library
        val item = data?.items?.find { it.id == selected }
        LaunchedEffect(data) {
            if (data != null && selected != null && item == null) { finish(); return@LaunchedEffect }
            if (item != null) {
                val own = item.previews.firstOrNull { it.task.taskInfo?.id == taskId }
                shell.clearActions()
                shell.title(if (builds) getString(R.string.ui_build_and_debug) else item.name)
                shell.subtitle(when {
                    builds -> item.name
                    item.published != null -> getString(R.string.formal_saved_build, item.published.build().take(8))
                    item.source == null -> getString(R.string.ui_built_in_aot_read_only_source)
                    else -> getString(R.string.studio_editable_summary, item.profiles)
                })
                if (builds) shell.action(R.drawable.studio_plus, R.string.workspace_compile, true) { chooseMode(item, true) }
                else if (own != null) {
                    shell.action(R.drawable.agent_stop, R.string.ui_end_preview, true) {
                        shell.confirm(WorkspaceConfirmation(getString(R.string.ui_end_preview), getString(R.string.studio_preview_end_note),
                            R.string.ui_end_preview, R.string.ui_cancel, { model.stop(own) }, {}))
                    }
                } else if (item.published == null) shell.action(if (item.source == null) R.drawable.studio_copy else R.drawable.studio_play,
                    if (item.source == null) R.string.ui_create_editable_copy else R.string.studio_launch, true) { launchDefault(item) }
                if (intent.getBooleanExtra("launchPreview", false)) {
                    intent.removeExtra("launchPreview")
                    if (item.previews.any { PreviewTask.pid(this@ManagerActivity, it.slot) != 0 })
                        android.widget.Toast.makeText(this@ManagerActivity, R.string.preview_in_use, android.widget.Toast.LENGTH_SHORT).show()
                    else if (item.published == null) launchDefault(item)
                }
            }
        }
        LaunchedEffect(model.openedTask, model.openedProject) {
            model.openedTask?.let { (id, task) -> model.openedTask = null; go(BuildActivity::class.java, id) { it.putExtra("task", task) } }
            model.openedProject?.let { id -> model.openedProject = null; go(ManagerActivity::class.java, id) }
        }
        RunnerPage(model.runnerProblem, probe = selected == null, showStatus = selected == null || model.runnerProblem != null) {
            Column(Modifier.fillMaxSize()) {
                if (model.busy && data == null) LinearProgressIndicator(Modifier.fillMaxWidth())
                if (model.notice.isNotEmpty()) Text(model.notice,
                    Modifier.heightIn(max = 76.dp).verticalScroll(rememberScrollState()).padding(10.dp))
                if (data == null && !model.busy) TextButton(onClick = { model.refresh(selected) }) { Text(stringResource(R.string.ui_reload_projects)) }
                if (data != null && selected == null) {
                    val extras = buildList<Pair<String, () -> Unit>> {
                        data.damaged.forEach { id -> add(getString(R.string.ui_repair_project) + id.take(8) to {
                            go(WorkspaceHistoryActivity::class.java, id)
                        }) }
                        data.previous?.let { prior -> add(action(R.string.ui_switch_to_previous_desktop) {
                            CapabilityReviewDialog.reviewDesktopSwitch(this@ManagerActivity, prior)
                        }) }
                        data.previousWallpaper?.let { prior -> add(action(R.string.previous_wallpaper) {
                            WallpaperDeployment.review(this@ManagerActivity, prior.project(), prior.build())
                        }) }
                    }
                    ProjectGallery(data, model.refreshCount, reading != null, extras, ::quickActions)
                } else if (item != null && data != null) {
                    Column(Modifier.verticalScroll(rememberScrollState()).padding(horizontal = 10.dp, vertical = 8.dp),
                        verticalArrangement = Arrangement.spacedBy(7.dp)) {
                        if (builds) History(item, data.history) else Details(item, data)
                        Spacer(Modifier.height(64.dp))
                    }
                }
            }
        }
        data?.items?.find { it.id == reading }?.let { ProjectReadme(it) { reading = null } }
        options?.let { (title, choices) ->
            WorkspaceDialog(onDismissRequest = { options = null }, title = { Text(title) }, text = {
                Column(Modifier.verticalScroll(rememberScrollState())) { choices.forEach { (label, act) ->
                    TextButton(onClick = { options = null; act() }, modifier = Modifier.fillMaxWidth()) { Text(label, Modifier.weight(1f)) }
                } }
            }, confirmButton = { Close { options = null } })
        }
        if (naming) {
            var name by rememberSaveable { mutableStateOf(item?.name.orEmpty()) }
            WorkspaceDialog(onDismissRequest = { naming = false }, title = { Text(stringResource(if (item == null) R.string.ui_new_blank_project else R.string.ui_copy_source_and_dependencies)) },
                text = { OutlinedTextField(name, { if (it.length <= 128) name = it }, singleLine = true, label = { Text(stringResource(R.string.ui_project_name)) }) },
                confirmButton = { Button(enabled = name.isNotBlank() && !model.busy, onClick = { naming = false; model.create(selected, item?.id, name) }) { Text(stringResource(R.string.ui_save)) } },
                dismissButton = { Close { naming = false } })
        }
    }

    @Composable private fun Details(item: ProjectItem, data: ProjectLibrary) {
        WorkspaceSection(R.string.gallery_details) {
            Entry(R.drawable.studio_file, R.string.gallery_readme, stringResource(R.string.gallery_readme_hint)) { reading = item.id }
        }
        if (item.source != null) WorkspaceSection(R.string.git_title) {
            Entry(R.drawable.studio_git, if (item.repository) R.string.git_manage else R.string.git_init,
                stringResource(if (item.repository) R.string.git_hint else R.string.git_init_hint)) {
                go(GitActivity::class.java, item.id) { it.putExtra("name", item.name) }
            }
        }
        WorkspaceSection(R.string.workspace_run_build) {
            if (item.source != null) {
                item.previews.forEach { preview ->
                    val own = preview.task.taskInfo?.id == taskId
                    val role = preview.task.taskInfo?.baseIntent?.getStringExtra(PreviewLayers.ROLE) ?: OutputTargets.HOME
                    WorkspaceRow(R.drawable.studio_play, stringResource(role.layerTitle()) + " · " + preview.slot.trimEnd('2').uppercase(), stringResource(if (own) R.string.own_preview else preview.status), {
                        if (PreviewTask.pid(this@ManagerActivity, preview.slot) != 0) preview.task.moveToFront()
                        else if (preview.jit) start(item, null, false) else selectBuild(item, false)
                    }, enabled = !own)
                }
                Entry(R.drawable.studio_sliders, R.string.ui_preview_mode, if (item.jit) "JIT" else "AOT") { chooseMode(item, false) }
                val paperBuilds = item.builds.filter { OutputTargets.build(it.receipt.parent).has(OutputTargets.PAPER) }
                if (item.targets.containsAll(listOf(OutputTargets.HOME, OutputTargets.PAPER)) || paperBuilds.isNotEmpty()) {
                    Entry(R.drawable.studio_play, R.string.paper_preview, stringResource(R.string.tab_wallpaper)) {
                        val choices = buildList<Pair<String, () -> Unit>> {
                            if (OutputTargets.PAPER in item.targets) add("JIT" to { start(item, null, false, OutputTargets.PAPER) })
                            paperBuilds.forEach { b -> add("AOT · " + b.id().take(8) to { start(item, b, false, OutputTargets.PAPER) }) }
                        }
                        if (choices.size == 1) choices.single().second() else choose(R.string.paper_preview, choices)
                    }
                }
                Entry(R.drawable.studio_terminal, R.string.ui_build_and_debug, stringResource(R.string.studio_build_total, data.history.size)) {
                    go(ManagerActivity::class.java) { it.putExtra("builds", true) }
                }
            }
            Entry(R.drawable.studio_gallery, R.string.render_gallery, stringResource(R.string.render_hint)) {
                go(RenderGalleryActivity::class.java, item.id) { it.putExtra("name", item.name) }
            }
        }
        WorkspaceSection(R.string.workspace_desktop_config) {
            ProjectIconSetting(this@ManagerActivity, item.id, shell.appearance?.origin)
            ProjectAgentSettings(this@ManagerActivity, item.id)
            Entry(R.drawable.studio_sliders, R.string.ui_desktop_profiles, stringResource(R.string.workspace_profile_note)) { go(ProfilesActivity::class.java) }
            val wallpapers = item.builds.filter { runCatching { OutputTargets.build(it.receipt.parent).has(OutputTargets.PAPER) }.getOrDefault(false) }
            val activePaper = data.wallpaper?.takeIf { it.project() == item.id }
            if (wallpapers.isNotEmpty() || OutputTargets.PAPER in item.targets) Entry(R.drawable.studio_phone, R.string.publish_wallpaper,
                if (activePaper == null) stringResource(R.string.workspace_select_build)
                else stringResource(R.string.formal_saved_build, activePaper.build().take(8))) {
                if (wallpapers.isEmpty()) {
                    shell.confirm(WorkspaceConfirmation(getString(R.string.ui_aot_build_required), getString(R.string.ui_after_compiling_open_the_project_menu_to),
                        R.string.ui_compile_aot, R.string.ui_cancel, { model.build(item.id, "aot") }, {}))
                    return@Entry
                }
                choose(R.string.publish_wallpaper, wallpapers.map { b ->
                    ManagerWindow.timestamp(this@ManagerActivity, b.receipt.toFile().lastModified()) + " · " + b.id() to {
                        WallpaperDeployment.review(this@ManagerActivity, item.id, b.id())
                    }
                })
            }
            if (item.source == null || item.builds.any { OutputTargets.build(it.receipt.parent).has(OutputTargets.HOME) } ||
                OutputTargets.HOME in item.targets) {
                Entry(R.drawable.studio_phone, R.string.ui_set_as_startup_desktop, if (item.published != null)
                    stringResource(R.string.formal_saved_build, item.published.build().take(8))
                    else stringResource(if (item.source == null) R.string.ui_built_in_aot_read_only_source else R.string.workspace_select_build)) { selectBuild(item, true) }
            }
            Entry(R.drawable.studio_lock, R.string.ui_permissions_and_access_history, item.declarations?.let { stringResource(R.string.studio_cap_total, it) }.orEmpty()) {
                go(ProjectAccessActivity::class.java) {
                    val version = item.published ?: data.current.takeIf { active -> active.project() == item.id }
                    if (version != null && version.build().isNotEmpty()) it.putExtra("build", version.build())
                    if (item.published != null) it.putExtra("formalOnly", true)
                }
            }
        }
        if (item.source == null) WorkspaceSection(R.string.shared_title) {
            Entry(R.drawable.studio_box, R.string.ui_project_dependencies, stringResource(R.string.source_edit)) {
                go(PackagesActivity::class.java, ProfileStore.BUILTIN)
            }
        }
        if (item.source != null) WorkspaceSection(R.string.ui_project_source) {
            Entry(R.drawable.studio_box, R.string.ui_project_dependencies, stringResource(R.string.workspace_dependencies)) { go(PackagesActivity::class.java) }
            Entry(R.drawable.studio_clock, R.string.ui_change_history, stringResource(R.string.workspace_diff)) { go(WorkspaceHistoryActivity::class.java) }
            Entry(R.drawable.studio_file, R.string.ui_diagnostics_and_export, stringResource(R.string.workspace_logs)) { go(ProjectOutputActivity::class.java) }
            Entry(R.drawable.studio_copy, R.string.ui_copy_project, stringResource(R.string.ui_copy_source_and_dependencies)) { naming = true }
            Entry(R.drawable.studio_download, R.string.ui_replace_source, stringResource(R.string.ui_import_source_archive)) { pickArchive(item.id) }
            Entry(R.drawable.studio_file, R.string.ui_export_source, "") { exportId = item.id; export.launch(item.name + ".zip") }
            Entry(R.drawable.studio_trash, R.string.ui_delete_project, stringResource(R.string.studio_delete_project_note)) { go(ProjectRemovalActivity::class.java) { it.putExtra("target", item.id) } }
        }
    }

    @Composable private fun History(item: ProjectItem, history: List<BuildJobs.HistoryEntry>) {
        WorkspaceSection(R.string.studio_build_history) {
            if (history.isEmpty() && item.builds.isEmpty()) Text(stringResource(R.string.workspace_no_builds))
            history.forEach { row ->
                val state = when (row.state) {
                    "done" -> R.string.ui_build_complete
                    "failed" -> R.string.ui_build_failed
                    "cancelled" -> R.string.ui_build_cancelled
                    "queued" -> R.string.ui_build_queued
                    else -> R.string.workspace_compile
                }
                WorkspaceRow(R.drawable.studio_box, stringResource(R.string.studio_build_name, row.mode.uppercase()),
                    row.id + " · " + ManagerWindow.timestamp(this@ManagerActivity, row.time), { go(BuildActivity::class.java) { it.putExtra("task", row.id) } }, stringResource(state))
            }
            val known = history.mapNotNull { it.artifact }.toSet()
            item.builds.filter { it.id() !in known }.forEach { build ->
                WorkspaceRow(R.drawable.studio_box, stringResource(R.string.studio_build_name, "AOT"), build.id(), {
                    choose(R.string.ui_select_build, listOf(action(R.string.ui_preview_aot) { selectBuild(item, false, build) },
                        action(R.string.ui_set_as_desktop) { selectBuild(item, true, build) }))
                })
            }
        }
        WorkspaceSection(R.string.workspace_debug) {
            Entry(R.drawable.studio_file, R.string.ui_diagnostics_and_export, stringResource(R.string.workspace_logs)) { go(ProjectOutputActivity::class.java) }
            Entry(R.drawable.studio_clock, R.string.ui_change_history, stringResource(R.string.workspace_diff)) { go(WorkspaceHistoryActivity::class.java) }
        }
    }
    @Composable private fun Entry(icon: Int, label: Int, detail: String, run: () -> Unit) = WorkspaceRow(icon, stringResource(label), detail, run)
}
