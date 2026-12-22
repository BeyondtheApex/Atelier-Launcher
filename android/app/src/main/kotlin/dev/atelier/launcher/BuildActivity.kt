package dev.atelier.launcher

import android.content.Intent
import android.widget.Toast
import androidx.lifecycle.lifecycleScope
import android.app.Application
import android.os.Bundle
import android.text.format.DateFormat
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.background
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.ui.Alignment
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.sp
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow

internal data class BuildScreenState(val mode: String = "", val stage: String = "", val phases: List<String> = emptyList(),
    val output: String = "", val revision: String = "", val artifact: String = "", val duration: String = "",
    val problem: String = "", val running: Boolean = false, val canCancel: Boolean = false, val status: String = "")

internal class BuildReader(private val app: Application) : AndroidViewModel(app) {
    private var project = ""
    private var task = ""
    private var cursor = 0L
    private var eventCursor = 0L
    private var started = 0L
    private var lastTime = 0L
    private var polling: Job? = null
    private var cancelling: Job? = null
    val state = MutableStateFlow(BuildScreenState())

    fun connect(projectId: String, taskId: String) {
        project = projectId
        task = taskId
        polling?.cancel()
        polling = viewModelScope.launch {
            try {
                while (isActive) {
                    val row = withContext(Dispatchers.IO) { BuildJobs.get(app).events(project, task, cursor, eventCursor, 16384) }
                    cursor = (row["cursor"] as Number).toLong()
                    eventCursor = (row["eventCursor"] as Number).toLong()
                    val status = row["state"] as String
                    val stage = row["stage"] as String
                    val running = status == "queued" || status == "running"
                    val log = StringBuilder(state.value.output)
                    val phases = state.value.phases.toMutableList()
                    for (event in row["events"] as List<*>) {
                        val change = event as Map<*, *>
                        lastTime = (change["timeMs"] as Number).toLong()
                        if (started == 0L) started = lastTime
                        val label = stageName(change["state"] as String, change["stage"] as String)
                        if (phases.lastOrNull() != label) phases.add(label)
                        log.append(DateFormat.format("HH:mm:ss", lastTime)).append("  ").append(label).append('\n')
                    }
                    log.append(row["text"] as String)
                    val end = if (running) System.currentTimeMillis() else lastTime
                    state.value = BuildScreenState(row["mode"].toString(), stageName(status, stage), phases,
                        log.takeLast(32768).toString(), row["revision"] as? String ?: "", row["artifact"] as? String ?: "",
                        if (started > 0) app.getString(R.string.studio_seconds, maxOf(0L, end - started) / 1000) else "",
                        listOfNotNull(row["error"], row["message"]).joinToString(" "), running, running && stage != "cancelling", status)
                    if (row["more"] == true || (row["events"] as List<*>).size == 32) continue
                    if (!running) break
                    delay(750)
                }
            } catch (cancel: CancellationException) { throw cancel }
            catch (failure: Exception) { fail(failure) }
        }
    }

    fun disconnect() { polling?.cancel() }
    fun cancelBuild() {
        if (!state.value.canCancel || cancelling?.isActive == true) return
        state.value = state.value.copy(canCancel = false)
        cancelling = viewModelScope.launch {
            try { withContext(Dispatchers.IO) { BuildJobs.get(app).cancel(project, task) } }
            catch (cancel: CancellationException) { throw cancel }
            catch (failure: Exception) { fail(failure) }
        }
    }
    private fun fail(e: Exception) { state.value = state.value.copy(problem = app.getString(R.string.build_load_error, e.localizedMessage)) }
    private fun stageName(status: String, stage: String): String {
        val key = if (status == "running") stage else status
        return stages[key]?.let(app::getString) ?: key
    }
    companion object {
        private val stages = mapOf("queued" to R.string.ui_build_queued, "checking" to R.string.ui_checking_project,
            "cache" to R.string.ui_checking_existing_builds, "snapshot" to R.string.ui_preparing_source_snapshot,
            "preparing" to R.string.ui_preparing_compiler_tools, "gen_l10n" to R.string.generate_translations,
            "frontend" to R.string.ui_compiling_dart_entry_point_and_dependencies, "gen_snapshot" to R.string.ui_generating_aot_snapshot,
            "assets" to R.string.ui_packaging_assets, "publishing" to R.string.ui_saving_artifacts,
            "cancelling" to R.string.ui_cancelling, "done" to R.string.ui_build_complete,
            "cancelled" to R.string.ui_build_cancelled, "failed" to R.string.ui_build_failed)
    }
}

class BuildActivity : ComponentActivity() {
    private val reader by lazy { ViewModelProvider(this)[BuildReader::class.java] }
    private var dispatching by mutableStateOf(false)
    private lateinit var shell: WorkspaceWindow
    private val task get() = intent.getStringExtra("task").orEmpty()
    private val project get() = intent.getStringExtra("project").orEmpty()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        shell = WorkspaceWindow(this) {
            val state by reader.state.collectAsState()
            LaunchedEffect(state.mode) {
                if (state.mode.isNotBlank()) shell.title(getString(R.string.studio_build_name, state.mode.uppercase(java.util.Locale.ROOT)))
            }
            Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(12.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Surface(shape=MaterialTheme.shapes.medium, border=androidx.compose.foundation.BorderStroke(1.dp,MaterialTheme.colorScheme.outlineVariant)) {
                    SelectionContainer {
                        Column(Modifier.fillMaxWidth().padding(12.dp), verticalArrangement=Arrangement.spacedBy(8.dp)) {
                            BuildValue(R.string.ui_source_revision,state.revision.ifEmpty { stringResource(R.string.studio_no_build_revision) })
                            BuildValue(R.string.ui_artifact,state.artifact.ifEmpty { stringResource(R.string.studio_no_build_artifact) })
                        }
                    }
                }
                WorkspaceSection(R.string.workspace_progress, trailing = {
                    Text(listOf(state.stage,state.duration).filter(String::isNotBlank).joinToString(" · "), style=MaterialTheme.typography.labelSmall)
                }) {
                    FlowRow(horizontalArrangement=Arrangement.spacedBy(12.dp)) {
                        state.phases.forEachIndexed { index, label ->
                            val completed = index < state.phases.lastIndex || state.status == "done"
                            Row(Modifier.padding(vertical=5.dp), verticalAlignment=Alignment.CenterVertically) {
                                Box(Modifier.size(28.dp).background(if (completed) MaterialTheme.colorScheme.secondaryContainer else MaterialTheme.colorScheme.surfaceVariant,CircleShape),
                                    contentAlignment=Alignment.Center) {
                                    if (completed) Text("✓",color=MaterialTheme.colorScheme.onSecondaryContainer)
                                    else Icon(painterResource(R.drawable.studio_clock),null,Modifier.size(15.dp))
                                }
                                Text(label,Modifier.padding(start=6.dp),style=MaterialTheme.typography.bodySmall)
                            }
                        }
                    }
                    if (state.running) LinearProgressIndicator(Modifier.fillMaxWidth())
                    if (state.problem.isNotBlank()) Text(state.problem, color=MaterialTheme.colorScheme.error)
                }
                WorkspaceSection(R.string.workspace_output) {
                    SelectionContainer {
                        Text(state.output.trimEnd(), Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.surfaceVariant,
                            MaterialTheme.shapes.small).heightIn(max=280.dp).verticalScroll(rememberScrollState()).padding(12.dp),
                            fontFamily=FontFamily.Monospace,fontSize=12.sp,lineHeight=17.sp)
                    }
                }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp, androidx.compose.ui.Alignment.End)) {
                    when {
                        state.running -> OutlinedButton(onClick = reader::cancelBuild, enabled = state.canCancel) { Text(stringResource(R.string.ui_cancel_build)) }
                        state.status == "done" -> {
                            val origin = shell.appearance?.origin
                            val own = origin?.preview == true && origin.project == project && origin.mode.equals(state.mode, true)
                            Button(onClick = { select(false) }, enabled = !dispatching && !own) {
                                Text(stringResource(if (own) R.string.own_preview else R.string.studio_preview_build))
                            }
                            if (state.mode == "aot") {
                                val targets = remember(state.artifact) {
                                    PreviewLayers.targets(this@BuildActivity, project, state.artifact)
                                }
                                Column {
                                    if (targets.has(OutputTargets.HOME)) OutlinedButton(onClick = { select(true) }, enabled = !dispatching) {
                                        Text(stringResource(R.string.ui_set_as_startup_desktop))
                                    }
                                    if (targets.has(OutputTargets.PAPER) && PaperPolicy.standalone(this@BuildActivity, project)) OutlinedButton(onClick = {
                                        WallpaperDeployment.review(this@BuildActivity, project, state.artifact)
                                    }, enabled = !dispatching) { Text(stringResource(R.string.publish_wallpaper)) }
                                }
                            }
                        }
                        state.status.isNotEmpty() -> OutlinedButton(onClick = { rebuild(state.mode) }, enabled = !dispatching) { Text(stringResource(R.string.studio_rebuild)) }
                    }
                }
            }
        }
        lifecycleScope.launch {
            val name = withContext(Dispatchers.IO) { runCatching { ShellProjects(this@BuildActivity).get(project).name() }.getOrDefault(project) }
            shell.subtitle("$name / $task")
        }
        ManagerWindow.installShell(this, shell)
        setResult(RESULT_OK)
    }
    private fun action(block: suspend () -> Unit) {
        if (dispatching) return
        dispatching = true
        lifecycleScope.launch {
            try { block() }
            catch (cancel: CancellationException) { throw cancel }
            catch (error: Exception) { Toast.makeText(this@BuildActivity,error.localizedMessage,Toast.LENGTH_LONG).show() }
            finally { dispatching = false }
        }
    }
    private fun rebuild(mode: String) = action {
        val next = withContext(Dispatchers.IO) {
            BuildJobs.get(this@BuildActivity).start(project,java.util.UUID.randomUUID().toString(),mode,null,null).getValue("task") as String
        }
        startActivity(Intent(this@BuildActivity,BuildActivity::class.java).putExtra("project",project).putExtra("task",next))
        finish()
    }
    private fun select(desktop: Boolean) = action {
        val build = withContext(Dispatchers.IO) { BuildLaunch.read(this@BuildActivity,project,task) }
        val choices = withContext(Dispatchers.IO) { ProfileStore(this@BuildActivity).use { it.forProject(project).filterNot { row -> row.id().startsWith("wallpaper-") } } }
        val choose = Runnable {
            if (choices.size <= 1) launchSelected(build,choices.firstOrNull()?.id(),desktop)
            else HostDialogs.choose(this@BuildActivity,if (desktop) R.string.ui_choose_desktop_profile else R.string.ui_choose_preview_profile,
                choices.map { it.label(this@BuildActivity) },false,0,null) { launchSelected(build, choices[it.single()].id(), desktop) }
        }
        if (desktop) choose.run() else CapabilityReviewDialog.before(this@BuildActivity,project,build.artifact.takeIf { build.mode=="aot" },choose)
    }
    private fun launchSelected(build: BuildLaunch,source: String?,desktop: Boolean) {
        if (desktop) {
            val id = source ?: ProfileStore(this).use { DesktopDeployment.projectProfile(it.writableDatabase,ShellProjects(this).get(project)) }
            CapabilityReviewDialog.reviewDesktopSwitch(this, DesktopDeployment.Version(id, project, build.artifact))
            return
        }
        val jit = build.mode=="jit"
        val existing = PreviewTask.find(this,jit,project)
        val start = {
            lifecycleScope.launch {
                try { withContext(Dispatchers.IO) {
                    build.verify(this@BuildActivity)
                    PreviewTask.replace(this@BuildActivity,project,build.artifact.takeUnless { jit },source,existing,
                        build.artifact.takeIf { jit },build.revision.takeIf { jit })
                } } catch (cancel: CancellationException) { throw cancel }
                catch (error: Exception) { Toast.makeText(this@BuildActivity,error.localizedMessage,Toast.LENGTH_LONG).show() }
            }
        }
        if (existing == null || PreviewTask.pid(this,PreviewTask.slot(existing)) == 0) start()
        else if (shell.appearance?.origin?.preview == true) {
            Toast.makeText(this, if (existing.taskInfo?.id == taskId) R.string.own_preview else R.string.preview_in_use, Toast.LENGTH_SHORT).show()
        } else HostDialogs.message(this,R.string.ui_preview_already_open,getString(R.string.studio_replace_exact),R.string.ui_replace_preview,{ start() },R.string.ui_cancel,null)
    }
    override fun onResume() { super.onResume(); reader.connect(project, task) }
    override fun onPause() { reader.disconnect(); super.onPause() }
}


@Composable private fun BuildValue(label: Int, value: String) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement=Arrangement.spacedBy(10.dp)) {
        Text(stringResource(label).trim(), Modifier.width(78.dp), style=MaterialTheme.typography.labelMedium,
            color=MaterialTheme.colorScheme.onSurfaceVariant)
        Text(value,style=MaterialTheme.typography.bodySmall)
    }
}
