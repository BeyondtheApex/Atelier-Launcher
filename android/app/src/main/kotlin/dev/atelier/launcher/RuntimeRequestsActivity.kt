package dev.atelier.launcher

import android.app.Application
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.*

internal data class RequestItem(val action: RuntimeActions.Action, val source: String, val profileName: String?) {
    val label: Int get() = when (action.operation) {
        "preview.start" -> R.string.ui_open_preview
        "preview.restart" -> R.string.ui_restart_preview
        "preview.stop" -> R.string.ui_end_preview
        "runtime.activate" -> R.string.ui_activate_desktop_build
        "runtime.rollback" -> R.string.ui_restore_previous_desktop
        "profiles.select" -> R.string.ui_switch_desktop_profile
        else -> R.string.workspace_requests
    }
}

internal class RequestsState(private val app: Application) : AndroidViewModel(app) {
    val dispatch = RuntimeDispatch(app)
    var items by mutableStateOf(emptyList<RequestItem>())
        private set
    var notice by mutableStateOf("")
        private set
    var loaded by mutableStateOf(false)
        private set
    private var refreshJob: Job? = null

    fun refresh(message: String = "") {
        refreshJob?.cancel()
        refreshJob = viewModelScope.launch {
            try {
                items = withContext(Dispatchers.IO) {
                    ProfileStore(app).use { store ->
                        RuntimeActions.recoverManager(store.writableDatabase)
                        val projects = ShellProjects(app)
                        RuntimeActions.pending(store.readableDatabase).map { row ->
                            val name = if (row.project == ProfileStore.BUILTIN) app.getString(R.string.ui_built_in_desktop)
                                else try { projects.get(row.project).name() } catch (_: Exception) { row.project }
                            val profile = row.profile?.let { id -> if (row.operation == "profiles.select") CommonProfiles.list(store.readableDatabase).find { it.id == id }?.name ?: id else store.forProject(row.project).find { it.id() == id }?.displayName(app) ?: id }
                            RequestItem(row, name, profile)
                        }
                    }
                }
                notice = message
            } catch (cancel: CancellationException) { throw cancel }
            catch (error: Exception) { notice = app.getString(R.string.ui_could_not_load_requests) + error.localizedMessage }
            finally { loaded = true }
        }
    }

    fun execute(operation: () -> Int?) {
        viewModelScope.launch {
            try {
                val message = withContext(Dispatchers.IO) { operation() }
                refresh(message?.let(app::getString).orEmpty())
            } catch (cancel: CancellationException) { throw cancel }
            catch (error: Exception) { refresh(app.getString(R.string.ui_request_failed) + error.localizedMessage) }
        }
    }
}

class RuntimeRequestsActivity : ComponentActivity() {
    private val state by lazy { ViewModelProvider(this)[RequestsState::class.java] }
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val shell = WorkspaceWindow(this) { Screen() }
        shell.subtitle(R.string.studio_requests_intro)
        ManagerWindow.installShell(this, shell)
    }
    override fun onResume() { super.onResume(); state.refresh() }

    private fun dismiss(row: RuntimeActions.Action) = state.execute {
        if (state.dispatch.dismiss(row)) null else R.string.ui_request_already_handled
    }

    private fun review(row: RuntimeActions.Action) {
        lifecycleScope.launch {
            if (row.operation == "profiles.select") {
                try {
                    val active = withContext(Dispatchers.IO) {
                        ProfileStore(applicationContext).use { store ->
                            val db = store.writableDatabase
                            CommonProfiles.bind(store, row.project, requireNotNull(row.profile)) {
                                check(RuntimeActions.transition(it, row, "pending_user_action", "submitted", null))
                            }
                            DesktopDeployment.active(db).project() == row.project
                        }
                    }
                    state.refresh()
                    if (active) findViewById<WorkspaceWindow>(R.id.studio_workspace_window).desktopSetup.beforeLeaving(onlyPaper=true) {}
                } catch (e: Exception) {
                    state.execute { state.dispatch.fail(row,"pending_user_action",e); throw e }
                }
                return@launch
            }
            val target = try { withContext(Dispatchers.IO) { state.dispatch.inspect(row) } }
                catch (cancel: CancellationException) { throw cancel }
                catch (error: Exception) {
                    state.execute { state.dispatch.fail(row, "pending_user_action", error); throw error }
                    return@launch
                }
            if (isFinishing) return@launch
            val submit = Runnable { state.execute { state.dispatch.submit(this@RuntimeRequestsActivity, row, target) } }
            when {
                row.operation == "preview.stop" -> submit.run()
                target.version != null -> CapabilityReviewDialog.reviewDesktopSwitch(this@RuntimeRequestsActivity, target.version,
                    { digest -> state.execute { state.dispatch.submit(this@RuntimeRequestsActivity, row, target, digest) } }) { dismiss(row) }
                else -> CapabilityReviewDialog.before(this@RuntimeRequestsActivity, target.project, target.build, submit) { dismiss(row) }
            }
        }
    }

    @Composable private fun Screen() {
        var project by rememberSaveable { mutableStateOf<String?>(null) }
        var request by rememberSaveable { mutableStateOf<String?>(null) }
        val selection = state.items.find { it.action.project == project && it.action.request == request }
        LazyColumn(contentPadding = PaddingValues(12.dp)) {
            item {
                WorkspaceSection(R.string.workspace_pending) {
                    if (state.notice.isNotEmpty()) Text(state.notice)
                    if (state.items.isEmpty() && state.loaded) Text(stringResource(R.string.ui_no_pending_runtime_requests))
                    for (item in state.items) WorkspaceRow(R.drawable.studio_bell, stringResource(item.label), item.source, {
                        project = item.action.project
                        request = item.action.request
                    })
                }
            }
        }
        if (selection != null) {
            val row = selection.action
            val absent = stringResource(R.string.studio_unspecified)
            val close = { request = null }
            WorkspaceDialog(onDismissRequest = close, title = { Text(stringResource(R.string.studio_request_review)) }, text = {
                Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(7.dp)) {
                    Field(R.string.studio_request_operation, stringResource(selection.label))
                    Field(R.string.studio_request_id, row.request)
                    Field(R.string.studio_request_mode, if (row.operation.startsWith("preview.")) row.mode.uppercase() else absent)
                    Field(R.string.studio_request_profile, selection.profileName ?: absent)
                    Field(R.string.studio_request_build, row.build ?: absent)
                    if (row.operation.startsWith("preview.")) row.baseline?.let { Field(R.string.studio_request_target, it) }
                    Field(R.string.studio_request_source, selection.source + " · " + row.project)
                    Field(R.string.studio_access_status, stringResource(R.string.workspace_pending))
                }
            }, confirmButton = { Button(onClick = { close(); review(row) }) { Text(stringResource(R.string.ui_continue)) } },
                dismissButton = { Row {
                    TextButton(onClick = close) { Text(stringResource(R.string.ui_later)) }
                    TextButton(onClick = { close(); dismiss(row) }) { Text(stringResource(R.string.ui_reject)) }
                } })
        }
    }

    @Composable private fun Field(label: Int, value: String) {
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            Text(stringResource(label), Modifier.width(80.dp), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Text(value, style = MaterialTheme.typography.bodyMedium)
        }
    }
}
