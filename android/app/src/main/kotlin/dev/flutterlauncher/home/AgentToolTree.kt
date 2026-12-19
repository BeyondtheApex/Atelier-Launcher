package dev.flutterlauncher.home

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp

@Composable internal fun effortLabel(id: String) = stringResource(when (id) {
    "none" -> R.string.agent_effort_none
    "minimal" -> R.string.agent_effort_minimal
    "low" -> R.string.agent_effort_low
    "medium" -> R.string.agent_effort_medium
    "high" -> R.string.agent_effort_high
    "xhigh" -> R.string.agent_effort_xhigh
    "thinking_on" -> R.string.agent_thinking_on
    "thinking_off" -> R.string.agent_thinking_off
    else -> R.string.agent_effort_default
})

@Composable internal fun AgentEffortMenu(value: String, enabled: Boolean, change: (String) -> Unit) {
    var open by remember { mutableStateOf(false) }
    Box {
        TextButton({ open = true }, enabled = enabled, modifier = Modifier.height(38.dp),
            contentPadding = PaddingValues(horizontal = 6.dp)) {
            Text(stringResource(R.string.agent_effort) + " · " + effortLabel(value) + " ▾",
                style = MaterialTheme.typography.labelMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        DropdownMenu(open, { open = false }) {
            for (id in AgentReasoning.options) {
                if (id == "thinking_on") HorizontalDivider()
                DropdownMenuItem(text = {
                    Text(effortLabel(id) + when {
                        id.startsWith("thinking_") -> " · enable_thinking"
                        id.isEmpty() -> ""
                        else -> " · $id"
                    })
                }, leadingIcon = { RadioButton(value == id, null) }, enabled = enabled,
                    onClick = { change(id); open = false })
            }
        }
    }
}

@Composable internal fun AgentToolTree(state: AgentPanelState, defaults: Boolean, close: () -> Unit) {
    val version = remember { state.preferences.version }
    val stale = !defaults && version != state.preferences.version
    var selected by remember { mutableStateOf((if (defaults) state.defaultTools else state.selection).toSet()) }
    var pending by remember { mutableStateOf<Set<String>?>(null) }
    var skip by remember { mutableStateOf(false) }
    fun choose(next: Set<String>) {
        if (!state.skipScriptNotice && (next - selected).any { it in state.scriptTools }) pending = next
        else selected = next
    }
    if (pending != null) WorkspaceDialog(onDismissRequest = { pending = null },
        title = { Text(stringResource(R.string.runner_script_title)) },
        text = { Column {
            Text(stringResource(R.string.runner_script_notice))
            Row(verticalAlignment = Alignment.CenterVertically) {
                Checkbox(skip, { skip = it })
                Text(stringResource(R.string.runner_script_skip))
            }
        } },
        confirmButton = { Button({
            if (skip) state.skipScriptNotice = true
            selected = requireNotNull(pending)
            pending = null
        }) { Text(stringResource(R.string.ui_apply)) } },
        dismissButton = { TextButton({ pending = null }) { Text(stringResource(R.string.ui_cancel)) } })
    val expanded = remember { mutableStateMapOf<String, Boolean>() }
    val names = state.toolNames
    val groups = remember(names) { names.keys.sorted().groupBy(::agentToolGroup) }
    val ready = !state.loadingTools && state.toolCatalogError == null && !stale &&
        !state.sending && (defaults || state.canConfigure && state.model?.tools == true)
    LaunchedEffect(Unit) { state.catalog() }
    WorkspaceDialog(onDismissRequest = close, title = {
        Text(stringResource(if (defaults) R.string.agent_default_tools else R.string.agent_chat_tools))
    }, dismissButton = { Close(close) }, confirmButton = {
        Button(enabled = ready, onClick = {
            val tools = selected.sorted()
            if (defaults) state.saveDefaultTools(tools)
            else state.model?.let { state.configureChat(it, state.effort, tools, changedTools = true) }
            close()
        }) { Text(stringResource(R.string.ui_apply) + " · " + selected.size) }
    }, text = {
        Column {
            Text(stringResource(if (defaults) R.string.agent_defaults_note else R.string.agent_chat_note),
                style = MaterialTheme.typography.bodySmall)
            if (stale) Text(stringResource(R.string.agent_settings_stale), color = MaterialTheme.colorScheme.error)
            if (state.loadingTools) LinearProgressIndicator(Modifier.fillMaxWidth())
            state.toolCatalogError?.let {
                Text(it, color = MaterialTheme.colorScheme.error)
                TextButton(onClick = state::catalog) { Text(stringResource(R.string.ui_retry)) }
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                TextButton({ choose(names.keys.toSet()) }, enabled = ready) { Text(stringResource(R.string.agent_tools_all)) }
                TextButton({ selected = emptySet() }, enabled = ready) { Text(stringResource(R.string.agent_tools_clear)) }
                if (!defaults) TextButton({ choose(state.defaultTools.toSet()) }, enabled = ready) {
                    Text(stringResource(R.string.agent_tools_reset))
                }
            }
            LazyColumn(Modifier.weight(1f, fill = false)) {
                if (ready && names.isEmpty()) item { Text(stringResource(R.string.agent_no_tools)) }
                for ((group, ids) in groups) {
                    val count = ids.count { it in selected }
                    val open = expanded[group] == true
                    item(key = "group/$group") {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            TriStateCheckbox(when (count) {
                                0 -> ToggleableState.Off
                                ids.size -> ToggleableState.On
                                else -> ToggleableState.Indeterminate
                            }, { choose(toggleAgentTools(selected, ids)) })
                            Row(Modifier.weight(1f).clickable { expanded[group] = !open }.padding(vertical = 10.dp),
                                verticalAlignment = Alignment.CenterVertically) {
                                Text((if (open) "▾ " else "▸ ") + group, Modifier.weight(1f),
                                    style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                Text("$count / " + ids.size, style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.primary)
                            }
                        }
                    }
                    if (open) items(ids, key = { it }) { id ->
                        Row(Modifier.fillMaxWidth().clickable { choose(toggleAgentTools(selected, listOf(id))) }
                            .padding(start = 30.dp, top = 8.dp, bottom = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                            Checkbox(id in selected, null)
                            Text(names.getValue(id).removePrefix("$group."), Modifier.padding(start = 10.dp),
                                style = MaterialTheme.typography.bodyMedium)
                        }
                    }
                }
            }
        }
    })
}
