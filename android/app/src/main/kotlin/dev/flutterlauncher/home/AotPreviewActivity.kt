package dev.flutterlauncher.home

import android.app.PendingIntent
import android.content.Intent
import android.content.pm.PackageManager
import androidx.activity.addCallback
import dev.flutterlauncher.contract.PreviewExitGuard
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.lifecycleScope
import dev.flutterlauncher.contract.RunnerPeer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.UUID

/** Task root for one AOT preview. The companion renderer opens the selected candidate in its own UID. */
open class AotPreviewActivity : ComponentActivity() {
    internal val project get() = requireNotNull(intent.getStringExtra(PROJECT))
    internal val draft get() = requireNotNull(intent.getStringExtra("draft"))
    internal val session = UUID.randomUUID().toString()
    internal var queries: PreviewQuerySession? = null
        private set
    private var tools: PendingIntent? = null
    private var launch: Intent? = null
    @Volatile private var retired = false
    private var failureMessage by mutableStateOf<String?>(null)

    private val exitGuard = PreviewExitGuard(this)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        onBackPressedDispatcher.addCallback(this) { exitGuard.back(::finishAndRemoveTask) }
        checkPreviewRunner(this)?.let { status ->
            showRunnerPreviewGate(status)
            return
        }
        lifecycleScope.launch {
            try {
                val (buildId, declarations, uid) = withContext(Dispatchers.IO) {
                    val runnerUid = RunnerPeer.uid(this@AotPreviewActivity, RunnerPeer.RUNNER)
                    val build = ProjectCompiler(this@AotPreviewActivity).build(project, requireNotNull(intent.getStringExtra(BUILD)))
                    val receipt = build.receipt
                    check(BuildManifest.candidate(receipt.parent)) { getString(R.string.ui_rebuild_for_the_current_engine_first) }
                    val caps = ShellCapabilities.load(receipt.resolveSibling("declarations.json"))
                    PreviewTask.requireAccess(this@AotPreviewActivity, project, build.id(), caps)
                    Triple(build.id(), caps, runnerUid)
                }
                if (isFinishing || isDestroyed) return@launch
                current = this@AotPreviewActivity
                val query = PreviewQuerySession(this@AotPreviewActivity, project, session, declarations, uid) { !retired }
                queries = query
                val second = this@AotPreviewActivity is SecondAotPreviewActivity
                val uri = RunnerPeer.previewWindowUri(second, session, aot = true)
                val target = if (second) SecondAotToolsActivity::class.java else AotToolsActivity::class.java
                tools = PendingIntent.getActivity(this@AotPreviewActivity, 0,
                    Intent(this@AotPreviewActivity, target).setData(uri).putExtra("session", session),
                    PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_CANCEL_CURRENT)
                val screen = if (second) ".SecondRunnerAotWindow" else ".RunnerAotWindow"
                launch = Intent().setClassName(RunnerPeer.RUNNER, RunnerPeer.RUNNER + screen)
                    .setData(uri).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    .putExtras(PreviewLayers.args(this@AotPreviewActivity)).putExtra(PROJECT, project).putExtra("session", session).putExtra("tools", tools)
                    .putExtras(Bundle().apply {
                        putString("build", buildId)
                        putBinder("queries", query)
                        putBinder("windowOwner", query)
                    })
                showWindow()
            } catch (cancel: CancellationException) { throw cancel }
            catch (failure: Exception) { failed(failure) }
        }
    }

    private fun failed(failure: Exception) {
        runnerStatusResource(failure)?.let { status ->
            showRunnerPreviewGate(status)
            return
        }
        failureMessage = when (failure) {
            is PackageManager.NameNotFoundException -> getString(R.string.runner_absent)
            is SecurityException -> getString(R.string.runner_identity_mismatch)
            else -> getString(R.string.ui_preview_failed) + (failure.localizedMessage ?: getString(R.string.runner_unavailable))
        }
        launch = null
        setContent {
            WorkspaceTheme {
                Surface(Modifier.fillMaxSize()) {
                    Column(
                        Modifier.fillMaxSize().padding(24.dp),
                        verticalArrangement = Arrangement.spacedBy(16.dp)
                    ) {
                        Text(stringResource(R.string.ui_preview_failed_title), style = MaterialTheme.typography.titleLarge)
                        Text(failureMessage.orEmpty(), color = MaterialTheme.colorScheme.error)
                        Button(onClick = { finishAndRemoveTask() }) {
                            Text(stringResource(R.string.ui_end_preview))
                        }
                    }
                }
            }
        }
    }

    private fun showWindow() {
        val screen = launch ?: return
        if (!lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.RESUMED)) return
        launch = null
        try { startActivityForResult(screen, WINDOW) } catch (failure: RuntimeException) { failed(failure) }
    }
    override fun onPostResume() { super.onPostResume(); showWindow() }
    @Deprecated("Companion renderer window result")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == WINDOW) finishAndRemoveTask()
    }

    override fun onStop() { exitGuard.reset(); super.onStop() }

    override fun onDestroy() {
        retired = true
        if (current === this) current = null
        queries?.close()
        tools?.cancel()
        if (isFinishing) {
            val id = intent.getStringExtra("draft")
            if (id != null) kotlin.concurrent.thread(name = "discard-aot-draft") {
                ProfileStore(applicationContext).use { PreviewProfiles.discard(it, id) }
            }
        }
        super.onDestroy()
    }

    companion object {
        const val PROJECT = "project"
        const val BUILD = "build"
        private const val WINDOW = 1
        internal var current: AotPreviewActivity? = null
            private set
    }
}
