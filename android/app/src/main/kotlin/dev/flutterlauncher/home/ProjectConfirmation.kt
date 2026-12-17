package dev.flutterlauncher.home

import android.app.Activity
import android.app.Application
import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.concurrent.Executors

internal sealed interface ProjectDecision {
    data object Loading : ProjectDecision
    data class Choices(val projects: List<ShellProjects.Project>) : ProjectDecision
    data class Prompt(val title: String, val message: String) : ProjectDecision
    data class Failed(val code: String, val message: String) : ProjectDecision
    data class Completed(val id: String) : ProjectDecision
}

internal class ProjectConfirmationState(private val app: Application) : AndroidViewModel(app) {
    var decision by mutableStateOf<ProjectDecision>(ProjectDecision.Loading)
        private set
    var target: String? = null
        private set
    var accepted = false
        private set
    private var initialized = false
    private var request: ProjectCreations.Request? = null
    private var creating = false

    fun start(create: Boolean, intent: Intent, saved: Bundle?) {
        if (initialized) return
        initialized = true
        creating = create
        target = saved?.getString("target") ?: intent.getStringExtra("target")
        accepted = saved?.getBoolean("accepted") == true
        execute {
            if (create) request = ProjectCreations.Request(intent.getStringExtra("caller"), intent.getStringExtra("request"),
                intent.getStringExtra("name"), intent.getBooleanExtra("clone", false))
            if (accepted) perform() else inspect()
        }
    }

    fun choose(id: String) {
        if (decision !is ProjectDecision.Choices) return
        target = id
        execute(::inspect)
    }

    fun accept() {
        if (decision !is ProjectDecision.Prompt) return
        accepted = true
        execute(::perform)
    }

    private fun inspect(): ProjectDecision {
        if (creating) {
            val key = requireNotNull(request)
            ProjectCreations.completed(app, key)?.let { return ProjectDecision.Completed(it) }
            val caller = ProjectMetadata.summary(app, key.caller())
            return ProjectDecision.Prompt(app.getString(if (key.cloneSource()) R.string.ui_copy_current_project else R.string.ui_new_blank_project),
                app.getString(R.string.ui_source_project) + caller["name"] + " · " + key.caller() + app.getString(R.string.ui_new_project) + key.name())
        }
        val projects = ShellProjects(app)
        val id = target
        if (id == null) {
            val choices = projects.list()
            if (choices.isEmpty()) throw HostError("workspace_missing", app.getString(R.string.ui_no_projects_to_delete))
            return ProjectDecision.Choices(choices)
        }
        val project = projects.get(id)
        return ProjectDecision.Prompt(app.getString(R.string.ui_delete_named_project) + project.name(),
            project.id() + app.getString(R.string.ui_this_removes_the_source_builds_profiles_and))
    }

    private fun perform(): ProjectDecision {
        if (creating) return ProjectDecision.Completed(ProjectCreations.publish(app, requireNotNull(request)))
        val id = requireNotNull(target)
        ProjectRemoval.remove(app, id)
        return ProjectDecision.Completed(id)
    }

    private fun execute(operation: () -> ProjectDecision) {
        decision = ProjectDecision.Loading
        viewModelScope.launch {
            try { decision = withContext(worker) { operation() } }
            catch (cancel: CancellationException) { throw cancel }
            catch (error: Exception) {
                decision = ProjectDecision.Failed((error as? HostError)?.code ?: "host_failure", error.localizedMessage.orEmpty())
            }
        }
    }

    companion object {
        private val worker = Executors.newSingleThreadExecutor().asCoroutineDispatcher()
    }
}

abstract class ProjectConfirmationActivity : ComponentActivity() {
    protected abstract val creating: Boolean
    private val state by lazy { ViewModelProvider(this)[ProjectConfirmationState::class.java] }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        state.start(creating, intent, savedInstanceState)
        setContent {
            WorkspaceTheme {
                Surface(Modifier.fillMaxSize()) {
                    Column(Modifier.safeDrawingPadding().padding(16.dp)) {
                        Text(stringResource(if (creating) R.string.ui_preparing_project else R.string.ui_inspecting_project))
                    }
                    when (val step = state.decision) {
                        ProjectDecision.Loading -> Unit
                        is ProjectDecision.Completed -> LaunchedEffect(step.id) {
                            setResult(Activity.RESULT_OK, Intent().putExtra("id", step.id))
                            finish()
                        }
                        is ProjectDecision.Choices -> WorkspaceDialog(onDismissRequest = ::finish,
                            title = { Text(stringResource(R.string.ui_choose_project_to_delete)) },
                            text = { LazyColumn { items(step.projects) { project ->
                                TextButton(onClick = { state.choose(project.id()) }) { Text(project.name() + " · " + project.id().take(8)) }
                            } } }, confirmButton = { Close(::finish) })
                        is ProjectDecision.Prompt -> WorkspaceDialog(onDismissRequest = ::finish, title = { Text(step.title) }, text = { Text(step.message) },
                            confirmButton = { TextButton(onClick = state::accept) { Text(stringResource(if (creating) R.string.ui_create_project else R.string.ui_delete)) } },
                            dismissButton = { Close(::finish) })
                        is ProjectDecision.Failed -> {
                            LaunchedEffect(step) { setResult(Activity.RESULT_FIRST_USER, Intent().putExtra("error", step.code)) }
                            WorkspaceDialog(onDismissRequest = ::finish,
                                title = { Text(stringResource(if (creating) R.string.ui_could_not_create_project else R.string.ui_could_not_delete_project)) },
                                text = { Text(step.message) }, confirmButton = { TextButton(onClick = ::finish) { Text(stringResource(R.string.ui_back)) } })
                        }
                    }
                }
            }
        }
    }
    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putBoolean("accepted", state.accepted)
        outState.putString("target", state.target)
    }
}

class ProjectCreationActivity : ProjectConfirmationActivity() { override val creating = true }
class ProjectRemovalActivity : ProjectConfirmationActivity() { override val creating = false }
