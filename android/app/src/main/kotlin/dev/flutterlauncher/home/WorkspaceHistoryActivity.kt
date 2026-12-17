package dev.flutterlauncher.home

import android.app.Application
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.*

internal data class ChangeEntry(val id: String, val label: String, val time: Long, val files: Int, val restored: Boolean)
internal class HistoryState(private val app: Application) : AndroidViewModel(app) {
    val entries = mutableStateListOf<ChangeEntry>()
    var next by mutableStateOf<String?>(null)
    var selected by mutableStateOf<ChangeEntry?>(null)
    var paths by mutableStateOf(emptyList<String>())
    var diff by mutableStateOf<Pair<String, String>?>(null)
    var error by mutableStateOf("")
    var changed by mutableStateOf(false)
    var busy by mutableStateOf(false)
    var loaded = false

    private fun run(project: String, method: String, args: Map<String, Any>, done: (Map<*, *>) -> Unit) {
        if (busy) return
        busy = true
        viewModelScope.launch {
            try { done(withContext(Dispatchers.IO) { DraftTransfer.invoke(app, project, ProjectOperation(method, args)) }) }
            catch (cancel: CancellationException) { throw cancel }
            catch (failure: Exception) { error = failure.localizedMessage ?: app.getString(R.string.ui_operation_failed) }
            finally { busy = false }
        }
    }

    fun load(project: String, after: String) = run(project, "changes.list", mapOf("after" to after, "limit" to 25)) { page ->
        if (after.isEmpty()) entries.clear()
        for (item in page["items"] as List<*>) {
            val row = item as Map<*, *>
            entries.add(ChangeEntry(row["id"] as String, row["label"] as String, (row["createdMs"] as Number).toLong(),
                (row["fileCount"] as Number).toInt(), row["restored"] as Boolean))
        }
        next = page["next"] as? String
        loaded = true
    }

    fun inspect(project: String, row: ChangeEntry) = run(project, "files.diff", mapOf("checkpoint" to row.id)) {
        paths = (it["paths"] as List<*>).filterIsInstance<String>()
        selected = row
    }

    fun showFile(project: String, row: ChangeEntry, path: String) = run(project, "files.diff", mapOf("checkpoint" to row.id, "path" to path)) {
        val before = it["before"] as? String
        val after = it["after"] as? String
        val left = before.orEmpty()
        val right = after.orEmpty()
        val common = left.commonPrefixWith(right).length
        val tail = left.substring(common).commonSuffixWith(right.substring(common)).length
        fun fragment(value: String?): String {
            if (value == null) return app.getString(R.string.ui_file_missing)
            if (value.isEmpty()) return app.getString(R.string.ui_empty_file)
            val start = maxOf(0, common - 80)
            val end = minOf(value.length, start + 8000, value.length - tail + 80)
            return (if (start > 0) "…" else "") + value.substring(start, end) + if (end < value.length) "…" else ""
        }
        val line = 1 + left.take(common).count { c -> c == '\n' }
        diff = path to (app.getString(R.string.ui_starting_at_line) + line + app.getString(R.string.ui_before) +
            fragment(before) + app.getString(R.string.ui_after) + fragment(after))
    }

    fun undo(project: String, row: ChangeEntry) = run(project, "changes.restore", mapOf("checkpoint" to row.id)) {
        selected = null
        changed = true
        loaded = false
    }
}

class WorkspaceHistoryActivity : ComponentActivity() {
    private val model by lazy { ViewModelProvider(this)[HistoryState::class.java] }
    private val project get() = requireNotNull(intent.getStringExtra("project"))
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        ManagerWindow.installShell(this, WorkspaceWindow(this) { Screen() })
    }

    @Composable private fun Screen() {
        val selected = model.selected
        var confirm by remember { mutableStateOf(false) }
        LaunchedEffect(model.changed, model.busy) {
            if (model.changed) setResult(RESULT_OK)
            if (!model.loaded && !model.busy && model.error.isEmpty()) model.load(project, "")
        }
        LazyColumn(contentPadding = PaddingValues(12.dp)) {
            item {
                WorkspaceSection(R.string.workspace_history) {
                    if (model.entries.isEmpty() && model.loaded) Text(stringResource(R.string.ui_no_changes_in_this_workspace_yet))
                    for (row in model.entries) {
                        val count = row.files.toString() + stringResource(R.string.ui_files_count) +
                            if (row.restored) stringResource(R.string.ui_undone) else ""
                        WorkspaceRow(R.drawable.studio_clock, row.label, ManagerWindow.timestamp(this@WorkspaceHistoryActivity, row.time),
                            { model.inspect(project, row) }, count)
                    }
                    model.next?.let { token ->
                        TextButton(onClick = { model.load(project, token) }, enabled = !model.busy) { Text(stringResource(R.string.ui_view_more)) }
                    }
                }
            }
        }
        if (selected != null) WorkspaceDialog(onDismissRequest = { model.selected = null }, title = { Text(selected.label) },
            text = { LazyColumn {
                if (model.paths.isEmpty()) item { Text(stringResource(R.string.ui_no_files_changed_in_this_revision)) }
                items(model.paths) { path -> TextButton(onClick = { model.showFile(project, selected, path) }) { Text(path) } }
            } }, confirmButton = {
                if (!selected.restored && model.paths.isNotEmpty()) TextButton(onClick = { confirm = true }) { Text(stringResource(R.string.ui_undo_this_change)) }
            }, dismissButton = { Close { model.selected = null } })
        if (confirm && selected != null) WorkspaceDialog(onDismissRequest = { confirm = false }, title = { Text(stringResource(R.string.studio_undo_named, selected.label)) },
            text = { Text(stringResource(R.string.ui_restore_files) + model.paths.size + stringResource(R.string.ui_files_from_this_revision_later_edits_may)) },
            confirmButton = { TextButton(onClick = { confirm = false; model.undo(project, selected) }) { Text(stringResource(R.string.ui_undo_action)) } },
            dismissButton = { Close { confirm = false } })
        model.diff?.let { (path, text) ->
            WorkspaceDialog(onDismissRequest = { model.diff = null }, title = { Text(path) },
                text = { SelectionContainer { Text(text, Modifier.verticalScroll(rememberScrollState()), fontFamily = FontFamily.Monospace) } },
                confirmButton = { Close { model.diff = null } })
        }
        if (model.error.isNotEmpty()) WorkspaceDialog(onDismissRequest = { model.error = "" }, title = { Text(stringResource(R.string.ui_change_history)) },
            text = { Text(model.error) }, confirmButton = { Close { model.error = "" } })
    }
}
