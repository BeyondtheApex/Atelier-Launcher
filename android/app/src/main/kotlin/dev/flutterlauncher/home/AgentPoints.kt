package dev.flutterlauncher.home

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import org.json.JSONObject
import java.text.DateFormat
import java.util.Date

@Composable private fun PointRow(state: AgentPanelState, point: JSONObject, label: String, enabled: Boolean,
    boundary: String = "", click: () -> Unit) {
    val project = point.getString("project")
    val date = remember(point) { DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.MEDIUM).format(Date(point.getLong("time"))) }
    val colors = MaterialTheme.colorScheme
    Row(Modifier.fillMaxWidth().clickable(enabled = enabled, onClick = click)
        .padding(horizontal = 7.dp, vertical = 6.dp), verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        Icon(painterResource(R.drawable.agent_point), stringResource(R.string.agent_point), Modifier.size(16.dp), tint = colors.primary)
        Column(Modifier.weight(1f)) {
            if (boundary.isNotEmpty()) Text(boundary, style = MaterialTheme.typography.labelSmall, color = colors.primary)
            Text(point.getString("title"), style = MaterialTheme.typography.labelMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text((state.projectNames[project] ?: project) + " · " + date, style = MaterialTheme.typography.labelSmall,
                color = colors.onSurfaceVariant, maxLines = 2, overflow = TextOverflow.Ellipsis)
        }
        Text(label, color = if (enabled) colors.primary else colors.onSurfaceVariant,
            style = MaterialTheme.typography.labelMedium)
    }
}

@Composable internal fun AgentPointMarker(state: AgentPanelState, marker: AgentPointPosition, focused: String?) {
    val point = marker.point
    val id = point.getString("point")
    val edit = point.getString("project") in state.editableProjects
    val colors = MaterialTheme.colorScheme
    Surface(shape = MaterialTheme.shapes.small, color = colors.surface,
        border = if (focused == id) androidx.compose.foundation.BorderStroke(2.dp, colors.primary) else null) {
        PointRow(state, point, stringResource(if (edit) R.string.agent_point_preview else R.string.agent_point_locked),
            edit && !state.running && !state.undoBusy && !state.sending && !state.imageBusy,
            stringResource(if (marker.before) R.string.agent_point_before else R.string.agent_point_after)) {
            state.checkpoint("agent.previewPoint", JSONObject().put("point", id))
        }
    }
}

@Composable internal fun AgentPointHistory(state: AgentPanelState, modifier: Modifier) {
    var filters by remember { mutableStateOf(false) }
    var deleting by remember { mutableStateOf<JSONObject?>(null) }
    val enabled = !state.undoBusy && !state.sending && !state.imageBusy
    Column(modifier) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.weight(1f)) {
                val all = stringResource(R.string.agent_all_projects)
                TextButton(onClick = { filters = true }) {
                    Text((state.projectNames[state.projectFilter] ?: state.projectFilter.ifEmpty { all }) + " ▾",
                        maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
                DropdownMenu(filters, { filters = false }) {
                    val choices = (state.projectNames.keys + state.history.map { it.getString("project") })
                        .filter { it != ProfileStore.BUILTIN }.sortedBy { state.projectNames[it] ?: it }
                    for (id in listOf("") + choices) DropdownMenuItem(
                        text = { Text(state.projectNames[id] ?: id.ifEmpty { all }) },
                        onClick = { filters = false; state.projectFilter = id; state.browse(checkpoints = true) })
                }
            }
            if (state.sessionFilter.isNotEmpty()) TextButton(modifier = Modifier.weight(1f), onClick = {
                state.sessionFilter = ""; state.sessionLabel = ""; state.browse(checkpoints = true)
            }) { Text("× " + state.sessionLabel, maxLines = 1, overflow = TextOverflow.Ellipsis) }
        }
        LazyColumn(Modifier.weight(1f), contentPadding = PaddingValues(horizontal = 8.dp)) {
            if (!state.historyLoading && state.history.isEmpty()) item { Text(stringResource(R.string.agent_no_points)) }
            items(state.history, key = { it.getString("point") }) { row ->
                val editable = row.getBoolean("editable")
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(row.getString("chat"), Modifier.weight(1f).clickable {
                        state.sessionFilter = row.getString("session")
                        state.sessionLabel = row.getString("chat")
                        state.browse(checkpoints = true)
                    }.padding(vertical = 6.dp), style = MaterialTheme.typography.titleSmall,
                        maxLines = 1, overflow = TextOverflow.Ellipsis)
                    if (editable) AgentButton(R.drawable.studio_trash, R.string.agent_remove_point, enabled) { deleting = row }
                    else Text(stringResource(R.string.agent_point_locked), style = MaterialTheme.typography.labelSmall)
                }
                Text(stringResource(R.string.agent_point_kept, row.getString("after")), maxLines = 1,
                    overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodySmall)
                PointRow(state, row, stringResource(R.string.agent_point_locate), enabled) { state.locatePoint(row) }
                HorizontalDivider()
            }
            if (state.historyLoading) item { LinearProgressIndicator(Modifier.fillMaxWidth()) }
            else if (state.next != 0L) item { TextButton(onClick = { state.browse(true) }) { Text(stringResource(R.string.ui_more)) } }
        }
    }
    deleting?.let { row ->
        val close = { deleting = null }
        WorkspaceDialog(onDismissRequest = close, title = { Text(stringResource(R.string.agent_remove_point)) },
            text = { Column {
                Text(row.getString("chat"))
                PointRow(state, row, "", false) {}
                Text(stringResource(R.string.agent_remove_point_confirm))
            } }, dismissButton = { Close(close) }, confirmButton = {
                TextButton(enabled = enabled, onClick = { close(); state.removePoint(row) }) { Text(stringResource(R.string.agent_remove_point)) }
            })
    }
}

@Composable internal fun AgentPoints(state: AgentPanelState, collapse: () -> Unit) {
    var opened by remember { mutableStateOf(false) }
    AgentButton(R.drawable.agent_point, R.string.agent_point, !state.undoBusy && !state.sending) { opened = true }
    if (!opened) return
    val projects = state.editableProjects
    var project by remember(projects) { mutableStateOf(projects.singleOrNull()) }
    var name by remember { mutableStateOf("") }
    val close = { opened = false }
    WorkspaceDialog(onDismissRequest = close, title = { Text(stringResource(R.string.agent_point)) },
        dismissButton = { Close(close) }, confirmButton = {
            Button(enabled = project != null && !state.running && !state.undoBusy && !state.imageBusy, onClick = {
                close()
                state.checkpoint("agent.savePoint", JSONObject().put("project", project).put("title", name))
            }) { Text(stringResource(R.string.git_point_create)) }
        }, text = {
            LazyColumn(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                item {
                    Text(stringResource(if (projects.isEmpty()) R.string.agent_point_access else R.string.agent_point_note),
                        style = MaterialTheme.typography.bodySmall)
                }
                items(projects) { id ->
                    Row(Modifier.fillMaxWidth().clickable { project = id }.padding(vertical = 5.dp),
                        verticalAlignment = Alignment.CenterVertically) {
                        RadioButton(project == id, null)
                        Text(state.projectNames[id] ?: id, Modifier.padding(start = 8.dp))
                    }
                }
                if (projects.isNotEmpty()) item {
                    OutlinedTextField(name, { name = it.take(100) }, singleLine = true,
                        label = { Text(stringResource(R.string.git_point_name)) })
                }
                if (state.points.isNotEmpty()) item { HorizontalDivider() }
                if (state.undoBusy) item { LinearProgressIndicator(Modifier.fillMaxWidth()) }
                if (state.notice.isNotBlank()) item { Text(state.notice, color = MaterialTheme.colorScheme.error) }
                items(state.points.asReversed(), key = { it.getString("point") }) { point ->
                    PointRow(state, point, stringResource(R.string.agent_point_locate), !state.imageBusy && !state.undoBusy && !state.sending) {
                        close()
                        collapse()
                        state.locatePoint(point)
                    }
                }
            }
        })
}

@Composable internal fun AgentPointReview(state: AgentPanelState, preview: JSONObject) {
    val close = { state.pointPreview = null }
    val project = preview.getString("project")
    WorkspaceDialog(onDismissRequest = close, title = { Text(stringResource(R.string.agent_point_restore)) },
        dismissButton = { Close(close) }, confirmButton = {
            Button(onClick = { state.checkpoint("agent.restorePoint", preview) }, enabled = !state.undoBusy && !state.running) {
                Text(stringResource(R.string.agent_point_return))
            }
        }, text = {
            LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                item {
                    Text((state.projectNames[project] ?: project) + " · " + preview.getString("title"),
                        style = MaterialTheme.typography.titleSmall)
                    val kept = state.turns[preview.getString("turn")]?.prompt.orEmpty()
                    Text(stringResource(R.string.agent_point_kept, kept), maxLines = 2, overflow = TextOverflow.Ellipsis,
                        style = MaterialTheme.typography.bodySmall)
                    Text(stringResource(R.string.agent_point_rounds, preview.getInt("rounds"), preview.getInt("later")),
                        style = MaterialTheme.typography.bodyMedium)
                    val others = (state.projects.keys + AgentStore.strings(preview.getJSONArray("untouched"))) - project
                    if (others.isNotEmpty()) Text(stringResource(R.string.agent_point_untouched,
                        others.joinToString { state.projectNames[it] ?: it }), color = MaterialTheme.colorScheme.error,
                        style = MaterialTheme.typography.bodySmall)
                }
                if (preview.getBoolean("crossed")) item {
                    val unborn = stringResource(R.string.agent_point_unborn)
                    fun version(branch: String, head: String) = preview.getString(branch) + " · " +
                        preview.getString(head).take(8).ifEmpty { unborn }
                    Text(stringResource(R.string.agent_point_crossed, version("savedBranch", "savedHead"),
                        version("branch", "currentHead")), style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.primary)
                }
                if (preview.getJSONArray("work").length() + preview.getJSONArray("index").length() == 0) {
                    item { Text(stringResource(R.string.git_point_same)) }
                } else item {
                    Text(stringResource(R.string.agent_point_warning, preview.getInt("peers")),
                        color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
                }
                for ((key, title) in listOf("work" to R.string.git_point_work, "index" to R.string.git_point_index)) {
                    val files = AgentStore.strings(preview.getJSONArray(key))
                    if (files.isEmpty()) continue
                    item { Text(stringResource(title), style = MaterialTheme.typography.titleSmall) }
                    items(files) { file ->
                        Text(stringResource(when (file.first()) {
                            'D' -> R.string.agent_undo_delete
                            'A' -> R.string.agent_undo_restore
                            else -> R.string.agent_undo_revert
                        }, file.drop(1)), style = MaterialTheme.typography.bodySmall)
                    }
                }
            }
        })
}
