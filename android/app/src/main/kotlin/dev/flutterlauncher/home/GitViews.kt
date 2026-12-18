package dev.flutterlauncher.home

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import java.text.DateFormat
import java.util.Date

@Composable
internal fun GitTabs(selected: Int, change: (Int) -> Unit) {
    val colors = MaterialTheme.colorScheme
    Surface(Modifier.fillMaxWidth().padding(start = 60.dp, top = 6.dp, bottom = 12.dp),
        shape = MaterialTheme.shapes.large, color = colors.surfaceContainerHigh, shadowElevation = 2.dp) {
        Row(Modifier.height(48.dp), verticalAlignment = Alignment.CenterVertically) {
            listOf(R.string.git_changes, R.string.git_history, R.string.git_sync, R.string.git_settings).forEachIndexed { index, label ->
                Box(Modifier.weight(1f).fillMaxHeight().selectable(selected == index, role = Role.Tab,
                    onClick = { change(index) }), contentAlignment = Alignment.Center) {
                    Text(stringResource(label), style = MaterialTheme.typography.labelLarge, maxLines = 1,
                        color = if (selected == index) colors.primary else colors.onSurfaceVariant)
                    if (selected == index) Box(Modifier.align(Alignment.BottomCenter).size(26.dp, 3.dp).background(colors.primary))
                }
            }
        }
    }
}

@Composable
internal fun GitCommitPanel(state: GitState, page: GitPage) = with(state) {
    var expanded by rememberSaveable { mutableStateOf(false) }
    val count = page.staged.size
    val suggested = stringResource(R.string.git_suggest, count)
    Surface(Modifier.fillMaxWidth(), shape = MaterialTheme.shapes.medium, tonalElevation = 3.dp) {
        Column(Modifier.padding(horizontal = 12.dp).heightIn(max = 240.dp).verticalScroll(rememberScrollState())) {
            Row(Modifier.fillMaxWidth().heightIn(min = 46.dp).clickable { expanded = !expanded },
                verticalAlignment = Alignment.CenterVertically) {
                Glyph(R.drawable.studio_git)
                Text(stringResource(R.string.git_staged_count, count), Modifier.weight(1f).padding(start = 8.dp),
                    style = MaterialTheme.typography.titleSmall)
                Text(stringResource(if (expanded) R.string.git_collapse else R.string.git_review), color = MaterialTheme.colorScheme.primary)
                Text(if (expanded) "  ▾" else "  ▴")
            }
            if (expanded) {
                OutlinedTextField(message, { message = it }, Modifier.fillMaxWidth(), enabled = !busy,
                    maxLines = 3, label = { Text(stringResource(R.string.git_message)) }, placeholder = { Text(suggested) })
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(author + " · " + email, Modifier.weight(1f), style = MaterialTheme.typography.bodySmall, maxLines = 2)
                    Button(enabled = !busy && count > 0 && author.isNotBlank() && email.isNotBlank(), onClick = {
                        refresh(R.string.git_committed) {
                            project!!.commit(page.snapshot, author.trim(), email.trim(), message.trim().ifEmpty { suggested })
                            message = ""
                            expanded = false
                        }
                    }) { Text(stringResource(R.string.git_commit)) }
                }
            }
        }
    }
}

internal data class GitFileRow(val path: String, val depth: Int, val change: GitChange?)

internal fun fileRows(files: List<GitChange>, tree: Boolean, folded: Set<String>): List<GitFileRow> = buildList {
    val seen = mutableSetOf<String>()
    val ordered = files.sortedBy { if (tree) it.file.drop(1).replace('/', '\u0000') else it.file.drop(1) }
    for (file in ordered) {
        val path = file.file.drop(1)
        val parts = path.split('/')
        if (tree) {
            var dir = ""
            var hidden = false
            for (i in 0 until parts.lastIndex) {
                dir = if (dir.isEmpty()) parts[i] else dir + "/" + parts[i]
                if (seen.add(dir)) add(GitFileRow(dir, i, null))
                if (dir in folded) { hidden = true; break }
            }
            if (hidden) continue
        }
        add(GitFileRow(path, if (tree) parts.lastIndex else 0, file))
    }
}

@Composable
internal fun GitChanges(state: GitState, page: GitPage, patch: @Composable (GitChange) -> Unit) = with(state) {
    var tree by rememberSaveable { mutableStateOf(true) }
    var more by remember { mutableStateOf(false) }
    var shelves by remember { mutableStateOf(false) }
    var folded by remember { mutableStateOf(emptySet<String>()) }
    var confirm by remember { mutableStateOf<Pair<String, String>?>(null) }
    val dirty = page.dirty
    val head = page.info.head.isNotEmpty()
    val choices = mapOf("stash" to R.string.git_stash, "restore" to R.string.git_restore,
        "apply" to R.string.git_apply, "drop" to R.string.git_drop)
    confirm?.let { (op, value) ->
        val label = stringResource(choices.getValue(op))
        WorkspaceDialog(onDismissRequest = { confirm = null }, title = { Text(label) }, text = {
            Text(stringResource(when (op) {
                "restore" -> R.string.git_restore_note
                "stash" -> R.string.git_stash_note
                "drop" -> R.string.git_drop_note
                else -> R.string.git_apply_note
            }) + if (value.isEmpty()) "" else "\n" + value)
        }, dismissButton = { Close { confirm = null } }, confirmButton = {
            Button(onClick = {
                confirm = null
                shelves = false
                if (op == "drop") refresh { project!!.drop(value) }
                else task { review = project!!.localReview(page, op, value, label) }
            }) { Text(label) }
        })
    }
    if (shelves) WorkspaceDialog(onDismissRequest = { shelves = false }, title = { Text(stringResource(R.string.git_shelves)) },
        confirmButton = { Close { shelves = false } }, text = {
            LazyColumn {
                if (dirty) item { Text(stringResource(R.string.git_clean_first)) }
                items(page.shelves) { (hash, title) ->
                    Text(title, style = MaterialTheme.typography.titleSmall)
                    Row {
                        TextButton(onClick = { shelves = false; task { detail = title to project!!.diff(hash) } }) { Text(stringResource(R.string.git_files)) }
                        TextButton(enabled = !dirty, onClick = { confirm = "apply" to hash }) { Text(stringResource(R.string.git_apply)) }
                        TextButton(onClick = { confirm = "drop" to hash }) { Text(stringResource(R.string.git_drop)) }
                    }
                }
            }
        })
    Column(Modifier.fillMaxSize()) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Glyph(R.drawable.studio_git)
            Text(page.info.branch, Modifier.weight(1f).padding(start = 8.dp), maxLines = 1, overflow = TextOverflow.Ellipsis)
            IconButton(enabled = !busy, onClick = { tree = !tree }) {
                Icon(painterResource(if (tree) R.drawable.studio_menu else R.drawable.studio_folder),
                    stringResource(if (tree) R.string.git_flat else R.string.git_tree_view))
            }
            IconButton(enabled = !busy, onClick = { refresh() }) {
                Icon(painterResource(R.drawable.studio_refresh), stringResource(R.string.git_refresh))
            }
            Box {
                IconButton(enabled = !busy, onClick = { more = true }) {
                    Icon(painterResource(R.drawable.studio_more), stringResource(R.string.git_options))
                }
                DropdownMenu(more, onDismissRequest = { more = false }) {
                    DropdownMenuItem(text = { Text(stringResource(R.string.git_stash)) }, enabled = dirty && head, onClick = {
                        more = false
                        confirm = "stash" to (page.info.branch + " · " + DateFormat.getDateTimeInstance().format(Date()))
                    })
                    DropdownMenuItem(text = { Text(stringResource(R.string.git_shelves) + " · " + page.shelves.size) },
                        enabled = page.shelves.isNotEmpty(), onClick = { more = false; shelves = true })
                    DropdownMenuItem(text = { Text(stringResource(R.string.git_restore)) },
                        enabled = page.changes.isNotEmpty() && head, onClick = { more = false; confirm = "restore" to "" })
                }
            }
        }
        LazyColumn(Modifier.weight(1f).fillMaxWidth(), contentPadding = PaddingValues(bottom = 8.dp)) {
            if (!dirty) item { Text(stringResource(R.string.git_clean), Modifier.padding(vertical = 16.dp)) }
            for (staged in listOf(true, false)) {
                val files = if (staged) page.staged else page.changes
                if (files.isEmpty()) continue
                item(key = "section-$staged") {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(stringResource(if (staged) R.string.git_staged else R.string.git_working) + " · " + files.size,
                            Modifier.weight(1f), style = MaterialTheme.typography.titleSmall)
                        TextButton(enabled = !busy, onClick = { refresh { project!!.stageFiles(page.snapshot, emptyList(), staged) } }) {
                            Text(stringResource(if (staged) R.string.git_unstage_all else R.string.git_stage_all))
                        }
                    }
                }
                items(fileRows(files, tree, folded), key = { "$staged/" + it.path + if (it.change == null) "/" else "" }) { row ->
                    val path = row.path
                    val entry = row.change
                    var opened by rememberSaveable { mutableStateOf(false) }
                    Row(Modifier.fillMaxWidth().heightIn(min = 40.dp).clickable {
                        if (entry == null) folded = if (path in folded) folded - path else folded + path
                        else opened = !opened
                    }.padding(start = (row.depth.coerceAtMost(6) * 12).dp), verticalAlignment = Alignment.CenterVertically) {
                        if (entry == null) {
                            Text(if (path in folded) "▸  " else "▾  ")
                            Glyph(R.drawable.studio_folder)
                        } else {
                            Checkbox(staged, enabled = !busy, onCheckedChange = {
                                refresh { project!!.stageFiles(page.snapshot, listOf(path), staged) }
                            })
                        }
                        Text(if (tree) path.substringAfterLast('/') else path, Modifier.weight(1f).padding(horizontal = 6.dp),
                            style = MaterialTheme.typography.bodyMedium)
                        if (entry != null) Text(stringResource(when (entry.file.first()) {
                            'A' -> R.string.git_added
                            'D' -> R.string.git_deleted
                            else -> R.string.git_modified
                        }), color = if (entry.file.first() == 'D') MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary,
                            style = MaterialTheme.typography.labelMedium)
                    }
                    if (entry != null && opened) {
                        patch(entry)
                        if (!staged && head) TextButton(enabled = !busy, onClick = { confirm = "restore" to path }) {
                            Text(stringResource(R.string.git_restore_file))
                        }
                    }
                }
            }
        }
        if (dirty) GitCommitPanel(state, page)
    }
}

internal data class GitLane(val commit: List<String>, val node: Int, val above: List<String>, val below: List<String>,
    val parents: List<String>)

internal fun graphRows(history: List<List<String>>): List<GitLane> {
    val lanes = mutableListOf<String>()
    return history.map { commit ->
        val before = lanes.toList()
        val hash = commit[0]
        if (hash !in lanes) lanes.add(hash)
        val node = lanes.indexOf(hash)
        lanes.removeAt(node)
        val parents = commit[4].split(" ").filter { it.isNotEmpty() }
        parents.forEachIndexed { index, parent ->
            if (parent !in lanes) lanes.add((node + index).coerceAtMost(lanes.size), parent)
        }
        GitLane(commit, node, before, lanes.toList(), parents)
    }
}

@Composable
internal fun GitHistory(state: GitState, page: GitPage) = with(state) {
    val rows = remember(page.history) { graphRows(page.history) }
    val lanes = rows.maxOfOrNull { maxOf(it.above.size, it.below.size, it.node + 1) } ?: 1
    val scheme = MaterialTheme.colorScheme
    val inks = listOf(scheme.primary, scheme.tertiary, scheme.secondary, scheme.error)
    LazyColumn(Modifier.fillMaxSize()) {
        if (rows.isEmpty()) item { Text(stringResource(R.string.git_empty)) }
        items(rows, key = { it.commit.first() }) { row ->
            val (hash, name, time, title) = row.commit
            Row(Modifier.fillMaxWidth().height(IntrinsicSize.Min).clickable(enabled = !busy) {
                task { detail = title to project!!.diff(hash) }
            }, verticalAlignment = Alignment.CenterVertically) {
                Canvas(Modifier.width((lanes.coerceAtMost(7) * 15 + 16).dp).fillMaxHeight()) {
                    fun x(n: Int) = (n + .5f) * size.width / lanes
                    fun link(from: Int, to: Int, y1: Float, y2: Float, lane: Int) {
                        val mid = (y1 + y2) / 2
                        drawPath(Path().apply {
                            moveTo(x(from), y1)
                            cubicTo(x(from), mid, x(to), mid, x(to), y2)
                        }, inks[lane % inks.size], style = Stroke(2.dp.toPx()))
                    }
                    row.above.forEachIndexed { n, id ->
                        if (id == hash) link(n, row.node, 0f, center.y, n)
                        else link(n, row.below.indexOf(id), 0f, size.height, n)
                    }
                    row.parents.forEach { parent ->
                        val end = row.below.indexOf(parent)
                        link(row.node, end, center.y, size.height, end)
                    }
                    val point = Offset(x(row.node), center.y)
                    drawCircle(inks[row.node % inks.size], 5.dp.toPx(), point)
                    if (row.parents.size > 1) drawCircle(scheme.surface, 2.5.dp.toPx(), point)
                }
                Column(Modifier.weight(1f).padding(vertical = 10.dp)) {
                    val labels = row.commit[5]
                    if (labels.isNotBlank()) Text(labels, style = MaterialTheme.typography.labelMedium, color = scheme.primary)
                    Text(title, style = MaterialTheme.typography.titleSmall, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    val date = DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT).format(Date(time.toLong() * 1000))
                    Text(hash.take(7) + " · " + name + " · " + date, style = MaterialTheme.typography.bodySmall, color = scheme.onSurfaceVariant)
                }
            }
        }
        if (rows.size == limit) item {
            TextButton(enabled = !busy, onClick = { limit += 30; refresh() }) { Text(stringResource(R.string.git_more)) }
        }
    }
}
