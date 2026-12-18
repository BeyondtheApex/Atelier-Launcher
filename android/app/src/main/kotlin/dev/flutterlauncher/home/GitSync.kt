package dev.flutterlauncher.home

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

@Composable
internal fun GitSync(state: GitState, page: GitPage, settings: () -> Unit, push: () -> Unit, credentials: @Composable () -> Unit) = with(state) {
    val info = page.info
    val choices = conflictChoices
    var file by remember { mutableStateOf<String?>(null) }
    var login by remember { mutableStateOf(false) }
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)) {
        WorkspaceSection(R.string.git_sync, trailing = {
            TextButton(enabled = !busy, onClick = settings) { Text(stringResource(R.string.git_settings)) }
        }) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Glyph(R.drawable.studio_git)
                Text(info.branch, Modifier.weight(1f).padding(start = 8.dp), style = MaterialTheme.typography.titleMedium)
                if (info.url.isNotBlank()) Text(info.remote, color = MaterialTheme.colorScheme.primary)
            }
            if (info.url.isBlank() || url != info.url || remoteName != info.remote) {
                Text(stringResource(R.string.git_local_note))
                Button(onClick = settings) { Text(stringResource(R.string.git_connect)) }
            } else {
                Text(info.url, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Row(Modifier.padding(vertical = 12.dp), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    for ((title, count) in listOf(R.string.git_outgoing to info.ahead, R.string.git_incoming to info.behind)) {
                        Surface(Modifier.weight(1f), shape = MaterialTheme.shapes.medium, color = MaterialTheme.colorScheme.surfaceContainer) {
                            Row(Modifier.padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
                                Text(stringResource(title), Modifier.weight(1f), style = MaterialTheme.typography.labelLarge)
                                Text(if (info.tip.isEmpty()) "—" else count.toString(), style = MaterialTheme.typography.titleLarge)
                            }
                        }
                    }
                }
                if (info.head.isBlank() || info.tip.isBlank()) Text(stringResource(if (info.head.isBlank()) R.string.git_first else R.string.git_unknown),
                    style = MaterialTheme.typography.bodySmall)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(enabled = !busy, onClick = { network(false, info) }) { Text(stringResource(R.string.git_check)) }
                    if (info.behind > 0) OutlinedButton(enabled = !busy, onClick = {
                        task { detail = info.tip.take(8) to project!!.incoming(info) }
                    }) { Text(stringResource(R.string.git_files)) }
                    if (info.head.isNotEmpty() && info.behind == 0 && (info.tip.isEmpty() || info.ahead > 0))
                        Button(enabled = !busy, onClick = push) { Text(stringResource(R.string.git_upload)) }
                }
                val identity = identities.find { it.id == (if (GitEndpoint.parse(info.url).ssh) keyId else accountId) }
                TextButton(enabled = !busy, onClick = { login = !login }) {
                    Text(stringResource(R.string.git_login) + " · " + (identity?.label ?: if (GitEndpoint.parse(info.url).ssh) "SSH" else "HTTPS") +
                        if (login) "  ▴" else "  ▾")
                }
                if (login) credentials()
            }
        }
        if (info.behind > 0 && info.url == url && remoteName == info.remote) WorkspaceSection(
            if (page.conflicts.isEmpty()) R.string.git_receive else R.string.git_conflicts
        ) {
            if (page.dirty) Text(stringResource(R.string.git_clean_first))
            else {
                page.conflicts.forEach { path ->
                    WorkspaceRow(R.drawable.studio_file, path, stringResource(if (path in choices) R.string.git_resolved else R.string.git_choose),
                        { file = path }, enabled = !busy)
                }
                Button(enabled = !busy && choices.size == page.conflicts.size, onClick = {
                    val selected = choices.toMap()
                    task { review = project!!.receive(page, selected) }
                }) { Text(stringResource(if (info.ahead == 0) R.string.git_receive else R.string.git_merge)) }
            }
        }
    }
    file?.let { path ->
        var versions by remember(path) { mutableStateOf<List<String>?>(null) }
        var failed by remember(path) { mutableStateOf(false) }
        var mode by remember(path) { mutableStateOf(choices[path]?.mode.orEmpty()) }
        var merged by remember(path) { mutableStateOf(choices[path]?.text.orEmpty()) }
        LaunchedEffect(path) {
            try {
                versions = withContext(Dispatchers.IO) { listOf("ours", "theirs", "base").map { project!!.side(info, path, it) } }
                if (mode != "text") merged = versions!!.firstOrNull { it.startsWith("text:") }?.removePrefix("text:").orEmpty()
            } catch (_: Exception) { failed = true }
        }
        WorkspaceDialog(onDismissRequest = { file = null }, title = { Text(path) }, dismissButton = { Close { file = null } },
            confirmButton = { Button(enabled = mode.isNotEmpty() && versions != null, onClick = {
                choices[path] = GitChoice(mode, if (mode == "text") merged else "")
                file = null
            }) { Text(stringResource(R.string.ui_save)) } }, text = {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    if (failed) Text(stringResource(R.string.git_stale))
                    else if (versions == null) LinearProgressIndicator()
                    versions?.forEachIndexed { i, value ->
                        val side = listOf("ours", "theirs", "base")[i]
                        val label = stringResource(listOf(R.string.git_ours, R.string.git_theirs, R.string.git_base)[i])
                        if (i < 2) FilterChip(mode == side, { mode = side }, { Text(label) })
                        else Text(label, style = MaterialTheme.typography.labelLarge)
                        SelectionContainer {
                            Text(when (value) {
                                "binary" -> stringResource(R.string.git_binary)
                                "deleted" -> stringResource(R.string.git_deleted)
                                else -> value.removePrefix("text:")
                            }, Modifier.heightIn(max = 148.dp).verticalScroll(rememberScrollState()), style = MaterialTheme.typography.bodySmall)
                        }
                    }
                    if (versions?.none { it == "binary" } == true) {
                        FilterChip(mode == "text", { mode = "text" }, { Text(stringResource(R.string.git_custom)) })
                        if (mode == "text") OutlinedTextField(merged, { merged = it }, Modifier.fillMaxWidth(), minLines = 4, maxLines = 10)
                    }
                }
            })
    }
}
