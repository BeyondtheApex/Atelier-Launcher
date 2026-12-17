package dev.flutterlauncher.home

import android.app.Activity
import android.app.Application
import android.net.Uri
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.*

internal data class DiagnosticEntry(val message: String, val metadata: String, val location: String)

internal class OutputState(private val app: Application) : AndroidViewModel(app) {
    var locations by mutableStateOf<Map<String, Any>?>(null)
        private set
    var projectName by mutableStateOf("")
        private set
    val records = mutableStateListOf<DiagnosticEntry>()
    var more by mutableStateOf(false)
        private set
    var notice by mutableStateOf("")
        private set
    var loading by mutableStateOf(false)
        private set
    private var cursor = Long.MAX_VALUE

    fun load(project: String) {
        if (loading || locations != null && !more) return
        loading = true
        viewModelScope.launch {
            try {
                if (locations == null) {
                    val info = withContext(Dispatchers.IO) { ShellProjects(app).get(project).name() to ProjectLogs(app, project).locations() }
                    projectName = info.first
                    locations = info.second
                }
                val page = withContext(Dispatchers.IO) { PreviewDiagnostics(app).use { it.older(project, cursor) } }
                for (event in page["items"] as List<*>) {
                    val row = event as Map<*, *>
                    val message = row["message"] as String
                    val location = if ("path" in row) "\n" + row["path"] + ":" + row["line"] + ":" + row["columnNumber"] else ""
                    val metadata = listOf(ManagerWindow.timestamp(app, (row["timeMs"] as Number).toLong()),row["stage"],row["severity"]).joinToString(" · ")
                    records.add(DiagnosticEntry(message, metadata, location.trim()))
                }
                more = page["more"] == true
                if (more) cursor = (page["cursor"] as Number).toLong()
            } catch (cancel: CancellationException) { throw cancel }
            catch (e: Exception) { notice = e.localizedMessage ?: app.getString(R.string.ui_operation_failed); more = true }
            finally { loading = false }
        }
    }

    fun write(document: ProjectDocument, uri: Uri) {
        viewModelScope.launch {
            try {
                withContext(Dispatchers.IO) { document.write(app, uri) }
                notice = app.getString(R.string.ui_exported)
            } catch (cancel: CancellationException) { throw cancel }
            catch (e: Exception) { notice = app.getString(R.string.ui_export_failed) + e.localizedMessage }
        }
    }
}

class ProjectOutputActivity : ComponentActivity() {
    private val project get() = requireNotNull(intent.getStringExtra("project"))
    private val state by lazy { ViewModelProvider(this)[OutputState::class.java] }
    private lateinit var shell: WorkspaceWindow
    private var pending: ProjectDocument? = null
    private val picker = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        val document = pending
        pending = null
        val uri = result.data?.data
        if (document != null && result.resultCode == Activity.RESULT_OK && uri != null) state.write(document, uri)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (savedInstanceState?.getBoolean("choosing") == true) {
            pending = ProjectDocument(project, savedInstanceState.getBoolean("sources"), savedInstanceState.getString("build"), null)
        }
        if (state.locations == null) state.load(project)
        shell = WorkspaceWindow(this) { Screen() }
        ManagerWindow.installShell(this,shell)
    }

    @Composable private fun Screen() {
        LaunchedEffect(state.projectName) { shell.subtitle(state.projectName) }
        var entry by rememberSaveable { mutableIntStateOf(-1) }
        var paths by rememberSaveable { mutableStateOf(false) }
        val locations = state.locations
        if (paths && locations != null) WorkspaceDialog(onDismissRequest={paths=false},
            title={Text(stringResource(R.string.workspace_paths))},
            text={SelectionContainer { Text(stringResource(R.string.project_output, locations.getValue("sources"),locations.getValue("buildLogs"))) }},
            confirmButton={Close { paths=false }})
        state.records.getOrNull(entry)?.let { record ->
            WorkspaceDialog(onDismissRequest={entry=-1},title={Text(stringResource(R.string.studio_diagnostic_details))},
                text={SelectionContainer { Text(listOf(record.metadata,record.location,record.message).filter(String::isNotBlank).joinToString("\n"),
                    Modifier.verticalScroll(rememberScrollState())) }},confirmButton={Close {entry=-1}})
        }
        LazyColumn(contentPadding = PaddingValues(12.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            item {
                WorkspaceSection(R.string.workspace_export_files, trailing = {
                    if (locations != null) TextButton(onClick={paths=true}) {Text(stringResource(R.string.workspace_paths))}
                }) {
                    if (locations == null && state.loading) Text(stringResource(R.string.ui_loading_project_output))
                    if (locations != null) {
                        WorkspaceRow(R.drawable.studio_file, stringResource(R.string.ui_export_workspace_source), stringResource(R.string.studio_zip_source), { choose(true, null) })
                        val build = locations["latestBuild"] as? String
                        WorkspaceRow(R.drawable.studio_terminal, stringResource(R.string.ui_export_latest_build_log), build ?: stringResource(R.string.workspace_no_builds), {
                            if (build != null) choose(false, build) else android.widget.Toast.makeText(this@ProjectOutputActivity, R.string.workspace_no_builds, android.widget.Toast.LENGTH_SHORT).show()
                        })
                        WorkspaceRow(R.drawable.studio_download, stringResource(R.string.ui_export_preview_diagnostics), stringResource(R.string.studio_export_records), { choose(false, null) })
                    }
                }
            }
            item {
                WorkspaceSection(R.string.ui_preview_diagnostics) {
                    if (state.records.isEmpty() && !state.loading) Text(stringResource(R.string.ui_no_preview_diagnostics_yet))
                    state.records.forEachIndexed { index, record ->
                        WorkspaceRow(R.drawable.studio_activity, record.message.lineSequence().firstOrNull().orEmpty().take(100),
                            record.metadata, { entry=index })
                    }
                    if (state.more) TextButton(onClick = { state.load(project) }, enabled = !state.loading) { Text(stringResource(R.string.ui_older_records)) }
                }
            }
            if (state.notice.isNotEmpty()) item { Text(state.notice) }
        }
    }

    private fun choose(sources: Boolean, build: String?) {
        val document = ProjectDocument(project, sources, build, null)
        pending = document
        picker.launch(document.destination())
    }
    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        pending?.let {
            outState.putBoolean("choosing", true)
            outState.putBoolean("sources", it.sources)
            outState.putString("build", it.build)
        }
    }
}
