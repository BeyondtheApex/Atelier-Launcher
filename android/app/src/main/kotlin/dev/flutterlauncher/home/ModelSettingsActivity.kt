package dev.flutterlauncher.home

import android.app.Application
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.input.*
import androidx.compose.ui.unit.dp
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.*

internal data class ModelDraft(val original: ModelStore.Profile?, val name: String = original?.name.orEmpty(),
    val protocol: String = original?.protocol ?: "chat", val endpoint: String = original?.endpoint.orEmpty(),
    val model: String = original?.model.orEmpty(), val key: String = "", val clear: Boolean = false,
    val streaming: Boolean = original?.streaming ?: true, val tools: Boolean = original?.tools ?: false,
    val images: Boolean = original?.images ?: false, val source: Boolean = original?.source ?: false,
    val logs: Boolean = original?.logs ?: false, val effort: String = original?.effort.orEmpty(),
    val window: String = (original?.budget?.contextLength ?: ContextBudget.DEFAULT_WINDOW).toString(),
    val output: String = (original?.budget?.maxOutputTokens ?: ContextBudget.DEFAULT_OUTPUT).toString())

internal class ModelSettingsState(private val app: Application) : AndroidViewModel(app) {
    var draft by mutableStateOf<ModelDraft?>(null)
    var profiles by mutableStateOf(emptyList<ModelStore.Profile>())
        private set
    var history by mutableStateOf(emptyList<String>())
        private set
    var error by mutableStateOf("")
    var busy by mutableStateOf(false)
        private set
    init { refresh() }
    fun refresh() = work(false) {}
    fun save(d: ModelDraft) = work(true) { store ->
        store.save(d.original, d.name, d.endpoint, d.model, d.key, d.clear, d.streaming, d.tools, d.source,
            d.logs, d.images, d.protocol, ContextBudget.parse(d.window, d.output), d.effort)
    }
    fun remove(profile: ModelStore.Profile) = work(true) { store -> store.remove(profile.id) }

    private fun work(leave: Boolean, operation: (ModelStore) -> Unit) {
        if (busy) return
        busy = true
        viewModelScope.launch {
            try {
                val result = withContext(Dispatchers.IO) {
                    ModelStore(app).use { store ->
                        operation(store)
                        store.profiles() to store.history(app)
                    }
                }
                profiles = result.first
                history = result.second
                if (leave) draft = null
            } catch (cancel: CancellationException) { throw cancel }
            catch (failure: Exception) {
                val label = (failure as? HostError)?.details as? Int
                error = label?.let(app::getString) ?: failure.localizedMessage ?: app.getString(R.string.ui_could_not_save_model_settings)
            } finally { busy = false }
        }
    }
}

class ModelSettingsActivity : ComponentActivity() {
    private val model by lazy { ViewModelProvider(this)[ModelSettingsState::class.java] }
    private lateinit var workspace: WorkspaceWindow

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        workspace = WorkspaceWindow(this) {
            val draft = model.draft
            LaunchedEffect(draft == null, draft?.original?.id) {
                workspace.clearActions()
                workspace.nested = draft != null
                if (draft == null) {
                    workspace.title(getString(R.string.workspace_models))
                    workspace.subtitle(R.string.workspace_models_intro)
                    workspace.action(R.drawable.studio_plus, R.string.ui_add_model, true) { model.draft = ModelDraft(null) }
                } else {
                    workspace.title(getString(if (draft.original == null) R.string.ui_add_model else R.string.agent_model_edit))
                    workspace.subtitle(draft.original?.name ?: getString(R.string.workspace_models))
                }
            }
            BackHandler(enabled = draft != null) { if (!model.busy) model.draft = null }
            if (draft == null) Catalog() else Editor(draft)
            if (model.error.isNotEmpty()) WorkspaceDialog(onDismissRequest = { model.error = "" }, text = { Text(model.error) },
                confirmButton = { TextButton(onClick = { model.error = "" }) { Text(stringResource(R.string.ui_close)) } })
        }
        ManagerWindow.installShell(this, workspace)
    }

    @Composable
    private fun Catalog() {
        var choosingIcon by rememberSaveable { mutableStateOf(false) }
        Column(Modifier.fillMaxSize().imePadding().verticalScroll(rememberScrollState()).padding(12.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            WorkspaceSection(R.string.ui_model_settings) {
                if (model.profiles.isEmpty() && !model.busy) {
                    Text(stringResource(R.string.agent_no_models))
                    Button(onClick = { model.draft = ModelDraft(null) }, modifier = Modifier.padding(top = 8.dp)) {
                        Glyph(R.drawable.studio_plus)
                        Spacer(Modifier.width(6.dp))
                        Text(stringResource(R.string.ui_add_model))
                    }
                }
                model.profiles.forEach { p ->
                    val protocol = if (p.protocol == "responses") R.string.studio_model_responses else R.string.studio_model_chat
                    WorkspaceRow(R.drawable.studio_sliders, p.name, p.model + " · " + stringResource(protocol), { model.draft = ModelDraft(p) })
                }
            }
            ModelSearchSettings()
            ModelReferenceSettings()
            WorkspaceSection(R.string.workspace_agent_entry) {
                WorkspaceRow(R.drawable.studio_folder, stringResource(R.string.ui_desktop_projects), stringResource(R.string.agent_per_project), workspace::projects)
                WorkspaceRow(R.drawable.studio_spark, stringResource(R.string.agent_icon), stringResource(R.string.agent_icon_note),
                    { choosingIcon = true }, artwork = workspace.appearance?.agent)
            }
            if (choosingIcon) StudioIconPicker(StudioSettings.AGENT, workspace.appearance?.origin) { choosingIcon = false }
            WorkspaceSection(R.string.ui_recent_model_requests, trailing = {
                TextButton(onClick = model::refresh) { Text(stringResource(R.string.ui_refresh_history)) }
            }) {
                if (model.history.isEmpty()) Text(stringResource(R.string.ui_no_requests_yet))
                model.history.forEach { SelectionContainer { Text(it, Modifier.padding(vertical = 6.dp)) } }
            }
        }
    }

    @Composable
    private fun Editor(d: ModelDraft) {
        var deleting by rememberSaveable { mutableStateOf(false) }
        Column(Modifier.fillMaxSize().imePadding().verticalScroll(rememberScrollState()).padding(12.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            WorkspaceSection(R.string.agent_connection) {
                ModelFields({
                    Field(R.string.ui_profile_name, d.name, { model.draft = d.copy(name = it) })
                }, {
                    var expanded by remember { mutableStateOf(false) }
                    Box {
                        OutlinedButton(onClick = { expanded = true }, modifier = Modifier.fillMaxWidth()) {
                            Text(stringResource(R.string.ui_api_protocol) + " · " + stringResource(if (d.protocol == "responses") R.string.studio_model_responses else R.string.studio_model_chat))
                        }
                        DropdownMenu(expanded, { expanded = false }) {
                            for ((id, label) in listOf("chat" to R.string.studio_model_chat, "responses" to R.string.studio_model_responses)) {
                                DropdownMenuItem(text = { Text(stringResource(label)) }, onClick = { model.draft = d.copy(protocol = id); expanded = false })
                            }
                        }
                    }
                })
                ModelFields({
                    Field(R.string.ui_full_api_url, d.endpoint, { model.draft = d.copy(endpoint = it) }, KeyboardType.Uri,
                        if (d.protocol == "responses") R.string.studio_response_url else R.string.studio_chat_url)
                }, { Field(R.string.ui_model_id, d.model, { model.draft = d.copy(model = it) }) })
                ModelFields({
                    Field(if (d.original?.secret?.isNotEmpty() == true) R.string.ui_new_key_leave_blank_to_keep_existing else R.string.ui_api_key_optional,
                        d.key, { model.draft = d.copy(key = it) }, KeyboardType.Password)
                }, {
                    Option(R.string.ui_clear_saved_key, d.clear, enabled = d.original?.secret?.isNotEmpty() == true) {
                        model.draft = d.copy(clear = it)
                    }
                })
            }
            WorkspaceSection(R.string.workspace_model_caps) {
                AgentEffortMenu(d.effort, enabled = !model.busy) { model.draft = d.copy(effort = it) }
                Text(stringResource(R.string.agent_effort_note), style = MaterialTheme.typography.bodySmall)
                ModelFields({
                    Option(R.string.ui_streaming_responses, d.streaming) { model.draft = d.copy(streaming = it) }
                }, {
                    Option(R.string.ui_model_tool_support, d.tools) { model.draft = d.copy(tools = it) }
                })
                ModelFields({
                    Option(R.string.agent_vision, d.images) { model.draft = d.copy(images = it) }
                }, {
                    Option(R.string.ui_allow_selected_source_files, d.source) { model.draft = d.copy(source = it) }
                })
                ModelFields({
                    Option(R.string.ui_allow_selected_build_logs, d.logs) { model.draft = d.copy(logs = it) }
                }, {})
                Text(stringResource(R.string.ui_shells_with_model_access_can_send_text), style = MaterialTheme.typography.bodySmall)
            }
            WorkspaceSection(R.string.agent_limits) {
                Text(stringResource(R.string.ui_use_the_limits_for_your_deployment_the), style = MaterialTheme.typography.bodySmall)
                ModelFields({ Field(R.string.ui_context_window_tokens, d.window, { model.draft = d.copy(window = it) }, KeyboardType.Number) },
                    { Field(R.string.ui_maximum_output_tokens, d.output, { model.draft = d.copy(output = it) }, KeyboardType.Number) })
            }
            Row(Modifier.align(Alignment.End), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                if (d.original != null) OutlinedButton(onClick = { deleting = true }, enabled = !model.busy) { Text(stringResource(R.string.ui_delete_model)) }
                Button(onClick = { model.save(d) }, enabled = !model.busy) { Text(stringResource(R.string.ui_save_model)) }
            }
        }
        if (deleting && d.original != null) WorkspaceDialog(onDismissRequest = { deleting = false }, text = { Text(stringResource(R.string.ui_delete_this_profile_and_its_key)) },
            confirmButton = { TextButton(onClick = { deleting = false; model.remove(d.original) }) { Text(stringResource(R.string.ui_delete)) } },
            dismissButton = { Close { deleting = false } })
    }
}

@Composable
private fun ModelFields(left: @Composable () -> Unit, right: @Composable () -> Unit) {
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        if (maxWidth >= 460.dp) Row(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.weight(1f)) { left() }
            Box(Modifier.weight(1f)) { right() }
        } else Column { left(); right() }
    }
}

@Composable
private fun Field(label: Int, value: String, change: (String) -> Unit, type: KeyboardType = KeyboardType.Text, hint: Int? = null) {
    OutlinedTextField(value, change, Modifier.fillMaxWidth().padding(vertical = 3.dp), singleLine = true,
        label = { Text(stringResource(label)) }, placeholder = { hint?.let { Text(stringResource(it)) } },
        keyboardOptions = KeyboardOptions(keyboardType = type),
        visualTransformation = if (type == KeyboardType.Password) PasswordVisualTransformation() else VisualTransformation.None)
}

@Composable
internal fun Option(label: Int, value: Boolean, enabled: Boolean = true, change: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth().toggleable(value, enabled = enabled, role = Role.Checkbox, onValueChange = change)
        .heightIn(min = 48.dp).padding(horizontal = 12.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(stringResource(label), Modifier.weight(1f))
        Checkbox(value, onCheckedChange = null, enabled = enabled)
    }
}
