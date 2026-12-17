package dev.flutterlauncher.home

import android.os.Bundle
import android.net.Uri
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.*
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import androidx.activity.compose.setContent
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.ui.res.stringResource

/** The runner can present only the tools menu for the session the user launched. */
open class RunnerToolsActivity : PreviewToolsHost() {
    private lateinit var panel: PreviewDebugPanel

    private lateinit var owner: IncrementalCompiler
    private val control by lazy { RunnerPreviewControl(applicationContext, this is SecondRunnerToolsActivity) }
    private var sources by mutableStateOf<List<String>?>(null)
    private var busy by mutableStateOf(false)
    private var message by mutableStateOf<String?>(null)
    private var target: String? = null
    private var expected: String? = null
    private var loaded: String? = null
    private val picker = registerForActivityResult(ActivityResultContracts.OpenDocument(), ::document)

    private fun <T> perform(work: () -> T, done: (T) -> Unit) {
        if (busy) return
        busy = true
        lifecycleScope.launch {
            try {
                val value = withContext(Dispatchers.IO) {
                    check(JitPreparationActivity.session === owner)
                    if (owner.restartRequired) throw HostError("restart_required", "请重新打开预览")
                    work()
                }
                done(value)
            } catch (cancel: CancellationException) { throw cancel }
            catch (failure: Exception) { message = failure.localizedMessage ?: getString(R.string.ui_operation_failed) }
            finally { busy = false }
        }
    }

    private fun chooseSource() = perform({
        val paths = DraftTransfer(this, owner.project.id()).metadata("project.sourceFiles").getJSONArray("paths")
        (0 until paths.length()).map(paths::getString)
    }) { sources = it }

    private fun chooseDocument(name: String) = perform({
        RunnerSourceClient.fileRevision(this, owner.project.id(), name) to control.status(owner, null).getString("loadedRevision")
    }) { (revision, generation) ->
        target = name
        expected = revision
        loaded = generation
        sources = null
        picker.launch(arrayOf("*/*"))
    }

    private fun document(uri: Uri?) {
        val name = target ?: return
        val revision = expected ?: return
        val generation = loaded ?: return
        target = null
        if (uri == null || !::owner.isInitialized) return
        perform({
            val input = contentResolver.openInputStream(uri) ?: throw IOException(getString(R.string.ui_could_not_open_source_file))
            val text = input.use { stream ->
                ImportedFile.read(stream, cacheDir.toPath(), WorkspaceFiles.MAX_BYTES.toLong()).use {
                    WorkspaceFiles.decode(Files.readAllBytes(it.stage))
                }
            }
            val result = control.replaceSource(owner, name, revision, generation, text)
            if (!result.getBoolean("reassembled")) throw IOException(result.getString("warning"))
        }) {
            android.widget.Toast.makeText(this, R.string.ui_hot_reload_complete, android.widget.Toast.LENGTH_SHORT).show()
            finish()
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString("target", target)
        outState.putString("expected", expected)
        outState.putString("loaded", loaded)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val active = JitPreparationActivity.session
        if (active == null || active.sessionId != intent.getStringExtra("session") || active.project.id() != intent.getStringExtra("project")) {
            finish()
            return
        }
        val queries = active.queries ?: run { finish(); return }
        if (showAgent(queries.owner)) return
        owner = active
        target = savedInstanceState?.getString("target")
        expected = savedInstanceState?.getString("expected")
        loaded = savedInstanceState?.getString("loaded")
        panel = PreviewDebugPanel(this, { JitPreparationActivity.session?.takeIf { it === owner } }) { address ->
            check(JitPreparationActivity.session === owner)
            PreviewProvider.runnerDebug.call(this, this is SecondRunnerToolsActivity, owner.project.id(), owner.sessionId, false, address, false)
        }
        setContent {
            WorkspaceTheme {
                val files = sources
                val error = message
                if (error != null) WorkspaceDialog(onDismissRequest = { message = null },
                    title = { Text(stringResource(R.string.ui_preview_diagnostics)) }, text = { Text(error) },
                    confirmButton = { Close { message = null } })
                else if (files != null) PreviewSourcePicker(files, busy, { sources = null }, ::chooseDocument)
                else if (panel.visible) panel.Content()
                else PreviewToolsMenu(this, queries) {
                    PreviewToolButton(R.string.ui_replace_and_reload, enabled = !busy, click = ::chooseSource)
                    PreviewToolButton(R.string.ui_debug_connection, enabled = !busy) { panel.visible = true }
                }
            }
        }
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (::panel.isInitialized) panel.permissionResult(requestCode, grantResults)
    }
}

class SecondRunnerToolsActivity : RunnerToolsActivity()
