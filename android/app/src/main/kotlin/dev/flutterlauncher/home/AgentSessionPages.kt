package dev.flutterlauncher.home

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.*
import androidx.compose.ui.text.style.TextOverflow
import org.json.JSONObject

@Composable internal fun AgentModelMenu(state: AgentPanelState, expanded: Boolean, close: () -> Unit) {
    DropdownMenu(expanded, close) {
        Text(stringResource(R.string.agent_default_model), Modifier.padding(horizontal = 16.dp, vertical = 6.dp),
            style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary)
        if (state.session != null) Text(stringResource(R.string.agent_locked_model,
            state.model?.name ?: stringResource(R.string.agent_no_models)), Modifier.widthIn(max = 260.dp).padding(horizontal = 16.dp, vertical = 4.dp),
            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        state.models.forEach { profile ->
            DropdownMenuItem(text = {
                Column {
                    Text(profile.name, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text(profile.model, style = MaterialTheme.typography.bodySmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }, leadingIcon = { RadioButton(state.defaultModel?.id == profile.id, null) },
                enabled = !state.sending, onClick = { state.chooseModel(profile); close() })
        }
    }
}

@Composable internal fun AgentSettings(state:AgentPanelState, modifier:Modifier, openModels:()->Unit) {
    var menu by remember { mutableStateOf("") }
    var project by remember {mutableStateOf("")}
    val selected=remember { mutableStateListOf<String>() }
    Column(modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(8.dp),verticalArrangement=Arrangement.spacedBy(4.dp)) {
        Box {
            WorkspaceRow(R.drawable.studio_sliders, stringResource(R.string.agent_default_model),
                state.defaultModel?.let { it.name + " · " + it.model } ?: stringResource(R.string.agent_no_models),
                { menu = "model" }, enabled = !state.sending && state.models.isNotEmpty())
            AgentModelMenu(state, menu == "model") { menu = "" }
        }
        if (state.session != null) Text(stringResource(R.string.agent_locked_model,
            state.model?.name ?: stringResource(R.string.agent_no_models)), Modifier.padding(horizontal = 10.dp),
            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        TextButton(onClick=openModels){Text(stringResource(R.string.ui_open_model_settings))}
        if(state.scope.nativePanel) WorkspaceRow(R.drawable.studio_folder,stringResource(R.string.agent_projects),state.projects.keys.joinToString {state.projectNames[it] ?: it},{menu="projects"},state.projects.size.toString())
        val unavailable = when {
            state.model == null -> R.string.agent_no_models
            state.model?.tools != true -> R.string.agent_err_tools
            state.session != null && !state.scope.nativePanel -> R.string.agent_tools_locked
            else -> null
        }
        WorkspaceRow(R.drawable.studio_box, stringResource(R.string.agent_tools),
            unavailable?.let { stringResource(it) } ?: state.tools.joinToString(limit = 3), {
            if (unavailable == null) {
                selected.clear(); selected.addAll(state.tools); menu="tools"
                state.catalog()
            }
        }, if (unavailable == null) state.tools.size.toString() else "", enabled = unavailable == null)
    }
    val close={menu=""}
    when(menu) {
        "projects" -> AgentChoice(R.string.agent_projects,close) {
            (state.projectNames.keys+state.projects.keys).forEach {id ->
                TextButton(onClick={project=id;menu="grant"}) {Text((state.projectNames[id] ?: id)+" · "+stringResource(grantLabel(state.projects[id])))}
            }
        }
        "grant" -> AgentChoice(R.string.agent_projects,{menu="projects"}) {
            listOf("none","read","edit").forEach {mode-> TextButton(onClick={
                if(mode=="none")state.projects.remove(project) else state.projects[project]=mode
                state.permissions();menu="projects"
            }){Text(stringResource(grantLabel(mode)))} }
        }
        "tools" -> WorkspaceDialog(onDismissRequest=close,title={Text(stringResource(R.string.ui_tools_available_to_this_conversation))},
            text={LazyColumn {
                if (state.loadingTools) item { LinearProgressIndicator(Modifier.fillMaxWidth()) }
                state.toolCatalogError?.let { error -> item {
                    Text(error, color = MaterialTheme.colorScheme.error)
                    TextButton(onClick = state::catalog) { Text(stringResource(R.string.ui_retry)) }
                } }
                if (!state.loadingTools && state.toolCatalogError == null && state.toolNames.isEmpty()) {
                    item { Text(stringResource(R.string.agent_no_tools)) }
                }
                items(state.toolNames.keys.toList(),key={it}){id->
                Row(Modifier.fillMaxWidth().clickable{if(!selected.remove(id))selected.add(id)}.padding(horizontal=12.dp),verticalAlignment=Alignment.CenterVertically) {
                    Checkbox(id in selected,null);Text(state.toolNames.getValue(id),Modifier.padding(6.dp),fontSize=13.sp)
                }
            }}},confirmButton={Button(enabled = !state.loadingTools && state.toolCatalogError == null,
                onClick={state.tools.clear();state.tools.addAll(selected);state.permissions();close()}){Text(stringResource(R.string.ui_apply))}},
            dismissButton={Close(close)})
    }
}
private fun grantLabel(mode:String?)=when(mode){"read"->R.string.agent_read;"edit"->R.string.agent_edit;else->R.string.agent_detached}

@Composable internal fun AgentHistory(state:AgentPanelState,modifier:Modifier,archive:(String?,Map<String,Boolean>)->Unit) {
    var selected by remember {mutableStateOf("")}
    var action by remember {mutableStateOf("")}
    val close={action=""}
    Column(modifier.fillMaxWidth()) {
        if (state.scope.nativePanel) Row(Modifier.padding(horizontal = 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            FilterChip(!state.pointHistory, { state.browse() }, { Text(stringResource(R.string.ui_conversations)) })
            FilterChip(state.pointHistory, { state.browse(checkpoints = true) }, { Text(stringResource(R.string.agent_point)) })
        }
        if (state.scope.nativePanel && state.pointHistory) AgentPointHistory(state, Modifier.weight(1f))
        else SessionList(state, archive) { id -> selected = id; action = "actions" }
    }
    when(action) {
        "actions" -> AgentChoice(R.string.agent_session_actions,close) {
            TextButton(onClick={
                close()
                state.sessionFilter = selected
                state.sessionLabel = state.history.firstOrNull { it.getString("session") == selected }?.getString("title") ?: selected
                state.browse(checkpoints = true)
            }) { Text(stringResource(R.string.agent_point)) }
            TextButton(onClick={close();archive(selected,mapOf("backup" to true))}){Text(stringResource(R.string.agent_export_backup))}
            TextButton(onClick={action="flags"}){Text(stringResource(R.string.agent_export_diagnostics))}
            TextButton(onClick={action="delete"}){Text(stringResource(R.string.agent_delete))}
        }
        "delete" -> WorkspaceDialog(onDismissRequest=close,text={Text(stringResource(R.string.agent_confirm_delete))},
            confirmButton={TextButton(onClick={close();state.delete(selected)}){Text(stringResource(R.string.agent_delete))}},dismissButton={Close(close)})
        "flags" -> {
            val flags=remember {mutableStateMapOf<String,Boolean>()}
            WorkspaceDialog(onDismissRequest=close,title={Text(stringResource(R.string.agent_export_diagnostics))},text={
                Column {for((key,label) in listOf("messages" to R.string.agent_messages,"source" to R.string.agent_source_results,"images" to R.string.agent_original_images))
                    Row(Modifier.clickable{flags[key]=flags[key]!=true},verticalAlignment=Alignment.CenterVertically){Checkbox(flags[key]==true,null);Text(stringResource(label),Modifier.padding(6.dp))}
                }
            },confirmButton={Button(onClick={close();archive(selected,flags.toMap())}){Text(stringResource(R.string.ui_export))}},dismissButton={Close(close)})
        }
    }
}
@Composable internal fun AgentChoice(title:Int,close:()->Unit,body:@Composable ColumnScope.()->Unit) {
    WorkspaceDialog(onDismissRequest=close,title={Text(stringResource(title))},text={Column(Modifier.verticalScroll(rememberScrollState()),content=body)},
        confirmButton={TextButton(onClick=close){Text(stringResource(R.string.ui_close))}})
}

@Composable private fun SessionList(state: AgentPanelState, archive: (String?, Map<String, Boolean>) -> Unit, actions: (String) -> Unit) {
    LazyColumn(Modifier.fillMaxWidth(), contentPadding = PaddingValues(8.dp)) {
        if (state.scope.nativePanel) item {
            TextButton(onClick = { archive(null, emptyMap()) }) { Text(stringResource(R.string.agent_import_archive), fontSize = 12.sp) }
        }
        if(state.history.isEmpty())item {Text(stringResource(R.string.ui_no_conversations_yet))}
        items(state.history,key={it.getString("session")}){row->
            val id=row.getString("session")
            Row(verticalAlignment=Alignment.CenterVertically) {
                Column(Modifier.weight(1f).clickable{state.select(id)}.padding(vertical=5.dp)) {
                    Text(row.getString("title"),style=MaterialTheme.typography.titleSmall,maxLines=2)
                    val status=when(row.optString("state")) {
                        "done"->R.string.ui_completed;"queued"->R.string.ui_queued;"running"->R.string.ui_in_progress
                        "interrupted"->R.string.ui_interrupted;"cancelled"->R.string.ui_stopped;"error"->R.string.ui_error;else->R.string.ui_ready
                    }
                    Text(listOf(stringResource(status),row.optJSONObject("projects")?.keys()?.asSequence()?.joinToString {state.projectNames[it] ?: it}.orEmpty()).filter(String::isNotBlank).joinToString(" · "),fontSize=11.sp)
                }
                if(state.scope.nativePanel)AgentButton(R.drawable.agent_settings,R.string.agent_session_actions){actions(id)}
            }
            HorizontalDivider()
        }
        if(state.next!=0L)item {TextButton(onClick={state.browse(true)}){Text(stringResource(R.string.ui_more))}}
    }
}
