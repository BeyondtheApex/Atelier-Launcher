package dev.flutterlauncher.home

import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp

@Composable
internal fun PreviewSourcePicker(files: List<String>, busy: Boolean, close: () -> Unit, open: (String) -> Unit) {
    var directory by rememberSaveable { mutableStateOf("") }
    val prefix = if (directory.isEmpty()) "" else "$directory/"
    val parents = remember(directory) {
        if (directory.isEmpty()) listOf("") else listOf("") + directory.split('/').runningReduce { parent, name -> "$parent/$name" }
    }
    val entries = remember(files, prefix) {
        files.asSequence().filter { it.startsWith(prefix) && it != prefix }.map { it.removePrefix(prefix) }
            .map { path ->
                val folder = '/' in path
                SourceEntry(path.substringBefore('/'), folder)
            }.distinct().sortedWith(compareByDescending<SourceEntry> { it.folder }.thenBy { it.name }).toList()
    }
    val dismiss = {
        if (directory.isEmpty()) close()
        else directory = directory.substringBeforeLast('/', "")
    }
    CompositionLocalProvider(LocalManagementDialogs provides true) {
        WorkspaceDialog(onDismissRequest = dismiss,
            title = { Text(stringResource(R.string.ui_choose_a_project_file_to_update)) },
            text = {
                Column {
                    val scroll = rememberScrollState()
                    LaunchedEffect(directory, scroll.maxValue) { scroll.scrollTo(scroll.maxValue) }
                    Row(Modifier.fillMaxWidth().horizontalScroll(scroll), verticalAlignment = Alignment.CenterVertically) {
                        for (parent in parents) {
                            if (parent.isNotEmpty()) Icon(painterResource(R.drawable.studio_chev), null, Modifier.size(16.dp))
                            val label = if (parent.isEmpty()) stringResource(R.string.preview_source_root) else parent.substringAfterLast('/')
                            if (parent == directory) Text(label, Modifier.padding(horizontal = 10.dp, vertical = 12.dp),
                                style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurface)
                            else TextButton(onClick = { directory = parent }) { Text(label) }
                        }
                    }
                    HorizontalDivider()
                    if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
                    if (entries.isEmpty()) Text(stringResource(R.string.preview_source_empty), Modifier.padding(vertical = 16.dp))
                    key(directory) {
                        LazyColumn {
                            items(entries, key = { it.name }) { entry ->
                                val locked = !entry.folder && prefix.startsWith(".launcher/packages/")
                                Row(Modifier.fillMaxWidth().heightIn(min = 48.dp)
                                    .clickable(enabled = !busy && !locked, role = Role.Button) {
                                        val path = prefix + entry.name
                                        if (entry.folder) directory = path else open(path)
                                    }.padding(horizontal = 6.dp, vertical = 8.dp),
                                    horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
                                    Icon(painterResource(if (entry.folder) R.drawable.studio_folder else R.drawable.studio_file),
                                        null, Modifier.size(20.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
                                    Text(if (locked) stringResource(R.string.preview_read_only, entry.name) else entry.name, Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium,
                                        maxLines = 2, overflow = TextOverflow.Ellipsis)
                                    if (entry.folder) Icon(painterResource(R.drawable.studio_chev), null, Modifier.size(16.dp))
                                }
                            }
                        }
                    }
                }
            }, confirmButton = { Close(close) })
    }
}

private data class SourceEntry(val name: String, val folder: Boolean)
