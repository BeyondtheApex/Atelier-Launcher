package dev.flutterlauncher.home

import android.content.Intent
import android.app.PendingIntent
import android.content.pm.PackageManager
import android.content.res.Configuration
import androidx.activity.addCallback
import dev.flutterlauncher.contract.PreviewExitGuard
import android.os.Bundle
import android.os.SystemClock
import dev.flutterlauncher.contract.RunnerPeer
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import java.io.IOException
import java.util.UUID
import java.util.concurrent.Executors
import kotlinx.coroutines.delay

open class JitPreparationActivity : ComponentActivity() {
    private val peer by lazy { PreviewPeer(this, this is SecondJitPreparationActivity) }
    private val io = Executors.newSingleThreadExecutor()
    private lateinit var progress: JitStartupLog
    private var ready: IncrementalCompiler? = null
    private var launchFailure by mutableStateOf<Int?>(null)
    private var showingRunner = false
    private var toolsAction: PendingIntent? = null
    private val windowOwner = android.os.Binder()
    private var foreground = false
    private var stopped by mutableLongStateOf(0L)
    private var observingProgress by mutableStateOf(false)
    private val project get() = requireNotNull(intent.getStringExtra(AotPreviewActivity.PROJECT))

    private val exitGuard = PreviewExitGuard(this)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        onBackPressedDispatcher.addCallback(this) { exitGuard.back(::finishAndRemoveTask) }
        checkPreviewRunner(this)?.let { status ->
            showRunnerPreviewGate(status)
            return
        }
        val id = project
        val run = UUID.randomUUID().toString()
        val diagnostics = PreviewDiagnostics(applicationContext)
        progress = JitStartupLog(this, id, run, diagnostics, ProjectWorkspace.projects(this).resolve(id))
        setContent { WorkspaceTheme { Preparation() } }
        io.execute {
            diagnostics.use {
                try {
                    progress.stage(R.string.ui_waiting_for_workspace)
                    val selected = intent.getStringExtra("jitArtifact")?.let {
                        BuildLaunch(id,it,"jit",requireNotNull(intent.getStringExtra("expectedRevision"))).also { build -> build.verify(this) }
                    }
                    val compiler = DraftTransfer(this, id).withFrozenBuild { inputs, capabilities, archive ->
                        selected?.checkRevision(this, inputs.revision)
                        if (inputs.dataFormat != intent.getIntExtra(DataFormat.KEY, 1)) {
                            throw IOException(getString(R.string.ui_project_data_version_changed_reopen_the_preview))
                        }
                        val record = ShellProjects(this).get(id)
                        fun start() = IncrementalCompiler(this, record, run, progress, inputs, capabilities, archive)
                        try { start() }
                        catch (invalid: IncrementalCompiler.RejectedSeed) {
                            progress.output(getString(R.string.studio_seed_rejected))
                            android.system.Os.lseek(archive.fileDescriptor, 0, android.system.OsConstants.SEEK_SET)
                            start()
                        }
                    }
                    progress.stage(R.string.ui_compiled_starting_flutter_preview)
                    runOnUiThread {
                        if (isDestroyed || isFinishing) closeCompiler(compiler)
                        else { ready = compiler; launchReady() }
                    }
                } catch (error: Exception) {
                    progress.failed(error.message ?: error.toString())
                    val time = SystemClock.elapsedRealtime()
                    runOnUiThread { if (!isDestroyed && !isFinishing) stopped = time }
                }
            }
        }
    }

    @Composable
    private fun Preparation() {
        val configuration = androidx.compose.ui.platform.LocalConfiguration.current
        var sample by remember { mutableStateOf(progress.snapshot(-1)) }
        var output by remember { mutableStateOf(sample.text.orEmpty()) }
        var now by remember { mutableLongStateOf(SystemClock.elapsedRealtime()) }
        val scroll = rememberScrollState()
        LaunchedEffect(observingProgress, stopped, configuration) {
            if (observingProgress) {
                var revision = -1
                do {
                    val update = progress.snapshot(revision)
                    sample = update
                    val follow = !scroll.canScrollForward
                    update.text?.let { output = it }
                    revision = update.revision
                    now = if (stopped == 0L) SystemClock.elapsedRealtime() else stopped
                    if (follow && update.text != null) { withFrameNanos {}; scroll.scrollTo(scroll.maxValue) }
                    if (stopped != 0L) break
                    delay(1000)
                } while (true)
            }
        }
        Surface(Modifier.fillMaxSize()) {
            Column(Modifier.safeDrawingPadding().padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OriginHeading(stringResource(R.string.ui_preparing_jit_preview), AgentOverlay.appearance(this@JitPreparationActivity)?.origin, false)
                WorkspaceSection(R.string.workspace_progress) {
                    Text(sample.stage, style = MaterialTheme.typography.titleMedium)
                    val total = JitStartupLog.seconds(now - progress.started)
                    Text(if (stopped != 0L) stringResource(R.string.elapsed_total, total)
                        else stringResource(R.string.elapsed_stage, total, JitStartupLog.seconds(now - sample.stageStart)))
                    if (stopped == 0L) LinearProgressIndicator(Modifier.fillMaxWidth())
                    launchFailure?.let { message ->
                        Text(
                            stringResource(message),
                            color = MaterialTheme.colorScheme.error,
                            style = MaterialTheme.typography.bodyMedium
                        )
                    }
                }
                Column(Modifier.weight(1f)) {
                    WorkspaceSection(R.string.workspace_output) {
                        SelectionContainer { Text(output, Modifier.verticalScroll(scroll), fontFamily = FontFamily.Monospace) }
                    }
                }
                if (stopped != 0L) OutlinedButton(onClick = { startActivity(Intent(this@JitPreparationActivity, ProjectOutputActivity::class.java).putExtra("project", project)) }) {
                    Text(stringResource(R.string.ui_view_and_export_diagnostics))
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(onClick = { finishAndRemoveTask() }) { Text(stringResource(R.string.ui_end_preview)) }
                }
            }
        }
    }

    private fun launchReady() {
        val compiler = ready ?: return
        if (!foreground || isFinishing || showingRunner) return
        val screen = if (this is SecondJitPreparationActivity) ".SecondRunnerJitWindow" else ".RunnerJitWindow"
        try {
            val uid = RunnerPeer.uid(this, RunnerPeer.RUNNER)
            showingRunner = true
            session = compiler
            val querySession = PreviewQuerySession(this@JitPreparationActivity, project, compiler.sessionId, compiler.capabilities, uid) { session === compiler }
            compiler.queries = querySession
            val tools = if (this is SecondJitPreparationActivity) SecondRunnerToolsActivity::class.java else RunnerToolsActivity::class.java
            toolsAction = PendingIntent.getActivity(this, 0, Intent(this, tools)
                .setData(android.net.Uri.fromParts("preview", compiler.sessionId, null))
                .putExtra("project", project).putExtra("session", compiler.sessionId),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_CANCEL_CURRENT)
            startActivityForResult(Intent().setClassName(RunnerPeer.RUNNER, RunnerPeer.RUNNER + screen)
                .setData(RunnerPeer.previewWindowUri(this is SecondJitPreparationActivity, compiler.sessionId))
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                .putExtras(Bundle().apply {
                    putBinder("windowOwner", windowOwner)
                    putBinder("queries", querySession)
                })
                .putExtra("project", compiler.project.id()).putExtra("session", compiler.sessionId)
                .putExtras(PreviewLayers.args(this)).putExtra("tools", toolsAction), RUNNER_WINDOW)
        } catch (error: Exception) {
            showingRunner = false
            session = null
            compiler.queries?.close()
            ready = null
            closeCompiler(compiler)
            launchFailure = when (error) {
                is PackageManager.NameNotFoundException -> R.string.runner_absent
                is SecurityException -> R.string.runner_identity_mismatch
                else -> R.string.runner_unavailable
            }
            val runnerStatus = runnerStatusResource(error)
            if (runnerStatus != null) showRunnerPreviewGate(runnerStatus)
            else stopped = SystemClock.elapsedRealtime()
        }
    }

    @Deprecated("Activity result for the window in this preview task")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == RUNNER_WINDOW) finishAndRemoveTask()
    }
    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        setTitle(R.string.ui_preparing_jit_preview)
        AgentOverlay.configurationChanged(this)
    }
    override fun onResume() { super.onResume(); foreground = true; launchReady() }
    override fun onPause() { foreground = false; super.onPause() }
    override fun onStart() { super.onStart(); peer.started(); observingProgress = true }
    override fun onStop() { observingProgress = false; peer.stopped(); exitGuard.reset(); super.onStop() }
    override fun onDestroy() {
        ready?.queries?.close()
        toolsAction?.cancel()
        ready?.let(::closeCompiler)
        if (session === ready) session = null
        if (isFinishing) intent.getStringExtra("draft")?.let { draft ->
            io.execute { ProfileStore(applicationContext).use { PreviewProfiles.discard(it, draft) } }
        }
        io.shutdown()
        super.onDestroy()
    }
    private fun closeCompiler(compiler: IncrementalCompiler) { Thread(compiler::close, "close-frontend").start() }
    companion object {
        private const val RUNNER_WINDOW = 1
        @Volatile @JvmField internal var session: IncrementalCompiler? = null
        const val STARTED = "jitPreparationStarted"
    }
}

class SecondJitPreparationActivity : JitPreparationActivity()
