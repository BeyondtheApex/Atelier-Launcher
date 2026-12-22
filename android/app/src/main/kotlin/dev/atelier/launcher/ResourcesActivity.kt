package dev.atelier.launcher

import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import android.content.Intent
import android.os.Bundle
import android.text.format.Formatter
import androidx.activity.ComponentActivity
import androidx.lifecycle.ViewModelProvider
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.res.*
import androidx.compose.ui.unit.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.text.NumberFormat

class ResourcesActivity : ComponentActivity() {
    private val model by lazy { ViewModelProvider(this)[ResourceModel::class.java] }
    private lateinit var shell: WorkspaceWindow
    private var runnerIssue by mutableStateOf<Int?>(null)
    private var picking by mutableStateOf(false)
    private val tabs = listOf(R.string.workspace_disk_tab, R.string.studio_projects, R.string.studio_memory,
        R.string.studio_chats, R.string.studio_previews)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val sessions = intent.getBooleanExtra("previews", false)
        shell = WorkspaceWindow(this) { Screen(sessions) }
        shell.subtitle(if (sessions) R.string.workspace_sessions_intro else R.string.workspace_resources_intro)
        if (!sessions) shell.action(R.drawable.studio_refresh, R.string.resource_refresh, false, model::refresh)
        ManagerWindow.installShell(this, shell)
    }

    override fun onResume() {
        super.onResume()
        runnerIssue = if (intent.getBooleanExtra("previews", false)) checkPreviewRunner(this) else null
        if (runnerIssue == null) model.refresh()
    }

    private fun size(bytes: Long) = Formatter.formatFileSize(this, bytes)
    private fun kb(kbytes: Long) = if (kbytes < 0) "—" else size(kbytes * 1024)
    private fun measuredPss(kbytes: Long, partial: Boolean) =
        (if (partial && kbytes > 0) "≥ " else "") + kb(kbytes)
    private fun stamp(time: Long) = ManagerWindow.timestamp(this, time)

    @OptIn(ExperimentalLayoutApi::class)
    @Composable
    private fun Screen(sessions: Boolean) {
        val state by model.state.collectAsState()
        if (sessions) {
            val available = runnerIssue == null && state.runner?.resources != null
            LaunchedEffect(available) {
                shell.clearActions()
                if (available) shell.action(R.drawable.studio_plus, R.string.studio_launch, true) { picking = true }
            }
            if (!available) {
                Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(12.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    val issue = runnerIssue ?: state.runner?.status
                    if (issue != null) PreviewRunnerStatus(issue)
                    if (state.message.isNotEmpty()) Text(state.message)
                    if (state.busy) LinearProgressIndicator(Modifier.fillMaxWidth())
                    else OutlinedButton(onClick = {
                        runnerIssue = checkPreviewRunner(this@ResourcesActivity)
                        if (runnerIssue == null) model.refresh()
                    }) { Text(stringResource(R.string.resource_refresh)) }
                }
                return
            }
        }
        var tab by rememberSaveable { mutableIntStateOf(if (sessions) 4 else 0) }
        var group by rememberSaveable { mutableStateOf<DiskGroup?>(null) }
        var detail by rememberSaveable { mutableStateOf("") }
        var title by rememberSaveable { mutableStateOf("") }
        var clearing by rememberSaveable { mutableStateOf(false) }
        var selected by remember { mutableStateOf<PreviewEntry?>(null) }
        val explain: (String, String) -> Unit = { t, msg -> title = t; detail = msg }
        val wide = LocalConfiguration.current.screenWidthDp > 760
        val sample = state.sample
        Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = if (wide) 12.dp else 10.dp, vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(if (wide) 16.dp else 7.dp)) {
            if (state.busy) LinearProgressIndicator(Modifier.fillMaxWidth())
            if (state.message.isNotEmpty()) Text(state.message)
            if (!sessions) state.runner?.let { runner ->
                val stats = runner.resources
                WorkspaceSection(R.string.background_processes) {
                    WorkspaceRow(R.drawable.studio_terminal, stringResource(R.string.background_processes),
                        if (stats == null) stringResource(runner.status) else stringResource(R.string.background_usage,
                            stats.dartActive, measuredPss(stats.dartPssKb, stats.dartRuns.any { it.partial }), if (stats.dartDiskBytes < 0) "—" else size(stats.dartDiskBytes)),
                        { startActivity(Intent(this@ResourcesActivity, BackgroundProcessesActivity::class.java)) })
                    if (stats == null) {
                        PreviewRunnerStatus(runner.status)
                    }
                    for (run in stats?.dartRuns.orEmpty()) {
                        val pids = run.pids.joinToString().ifEmpty { "—" }
                        WorkspaceRow(R.drawable.studio_terminal, run.entry, stringResource(R.string.bg_run_usage,
                            run.mode, pids, measuredPss(run.pssKb, run.partial), if (run.diskBytes < 0) "—" else size(run.diskBytes)), {
                            startActivity(Intent(this@ResourcesActivity, BackgroundProcessesActivity::class.java).putExtra("run", run.run))
                        })
                    }
                }
            }
            if (sample != null) {
                if (!sessions && (state.runner?.resources?.workspaceDiskBytes ?: -1L) < 0)
                    Text(stringResource(R.string.render_incomplete), color = MaterialTheme.colorScheme.error)
                val buckets = remember(sample) { sample.disk.entries.groupBy { DiskGroup.forPath(it.key) } }
                val totals = remember(sample) { DiskGroup.entries.associateWith { category -> buckets[category].orEmpty().sumOf { it.value.allocated } } }
                val about = {
                    val before = state.previous
                    explain(getString(R.string.studio_sample), listOfNotNull(
                        getString(R.string.resource_totals, size(sample.allocated), size(sample.logical), kb(sample.pss)),
                        getString(R.string.resource_scan_basis, sample.allocated, sample.logical),
                        getString(R.string.resource_time, stamp(sample.memoryTime), sample.finished - sample.started),
                        state.runner?.let { runner ->
                            val resources = runner.resources
                            if (resources == null) getString(runner.status) else getString(
                                runner.status, runner.uid, size(resources.apkBytes), resources.processId,
                                kb(resources.processPssKb), stamp(resources.sampledAtMillis), kb(resources.processes.sumOf { it.pssKb })) + "\n" +
                                if (resources.workspaceDiskBytes < 0 || resources.compilerDiskBytes < 0 || resources.cacheDiskBytes < 0)
                                    getString(R.string.runner_disk_unavailable)
                                else getString(R.string.runner_disk_sample, resources.workspaceDiskBytes, resources.compilerDiskBytes,
                                    resources.cacheDiskBytes, resources.candidateDiskBytes, resources.sessionDiskBytes,
                                    resources.stagingDiskBytes, resources.historyDiskBytes)
                        },
                        before?.let { getString(R.string.resource_delta, sample.allocated - it.allocated, sample.pss - it.pss) }
                    ).joinToString("\n"))
                }
                val cleanable = (state.runner?.resources?.cleanableSourceBytes ?: 0L).coerceAtLeast(0)
                if (!sessions) {
                    ResourceMetrics(sample, cleanable, totals, state.history, about, { tab = 2 }, { clearing = true })
                    WorkspaceSection(R.string.studio_mix, trailing = {
                        Text(stringResource(R.string.workspace_total, size(sample.allocated)), style = MaterialTheme.typography.bodySmall)
                    }) {
                        Row(Modifier.padding(vertical = 8.dp).fillMaxWidth().height(if (wide) 16.dp else 10.dp).clip(RoundedCornerShape(4.dp)), horizontalArrangement = Arrangement.spacedBy(2.dp)) {
                            for ((kind, amount) in totals) if (amount > 0) Spacer(Modifier.weight(amount.toFloat()).fillMaxHeight().background(colorResource(kind.color)).clickable(onClickLabel = stringResource(kind.label)) { group = kind })
                        }
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(10.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            for (kind in DiskGroup.entries) Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                                Spacer(Modifier.size(7.dp).background(colorResource(kind.color), RoundedCornerShape(2.dp)))
                                Text(stringResource(kind.label), fontSize = 11.sp)
                            }
                        }
                    }
                }
                WorkspaceSection(if (sessions) R.string.workspace_running else R.string.workspace_breakdown, trailing = {
                    if (!sessions) TextButton(onClick = about) { Glyph(R.drawable.studio_clock); Text(stringResource(R.string.studio_sample)) }
                }) {
                    if (!sessions) {
                        ResourceTabs(tabs, tab) { tab = it }
                    }
                    when (tab) {
                        0 -> {
                            val percent = NumberFormat.getPercentInstance(resources.configuration.locales[0])
                            for ((kind, count) in totals) {
                                val fraction = count.toDouble() / maxOf(1, sample.allocated)
                                DiskRow(kind, size(count), fraction.toFloat(), percent.format(fraction)) { group = kind }
                            }
                            if (sample.unavailable.isNotEmpty()) TextButton(onClick = { explain(getString(R.string.resource_unavailable), sample.unavailable.joinToString("\n")) }) {
                                Text(stringResource(R.string.resource_unavailable))
                            }
                        }
                        1 -> {
                            Text(stringResource(R.string.resource_project_basis, size(sample.allocated - sample.projectBytes.values.sum())))
                            Ranked(sample.projectBytes, sample.owners, explain)
                        }
                        2 -> {
                            Text(stringResource(R.string.resource_shared))
                            for (p in sample.memory) {
                                val pss = kb(if (p.pss == 0L) -1 else p.pss)
                                WorkspaceRow(R.drawable.studio_activity, p.name, getString(R.string.studio_sample_memory, p.pid, pss), {
                                    val body = getString(R.string.studio_process_summary, p.pid, pss, kb(p.rss), kb(p.privateKb))
                                    explain(p.name, (listOf(body) + p.heaps.toSortedMap().map { (key, value) ->
                                        getString(R.string.studio_heap_usage, heapNames[key]?.let(::getString) ?: key, value)
                                    }).joinToString("\n"))
                                })
                            }
                        }
                        3 -> {
                            Text(stringResource(R.string.resource_session_basis))
                            Ranked(sample.sessionPayload, sample.sessionTitles, explain)
                        }
                        4 -> {
                            if (state.previews.isEmpty()) Text(stringResource(R.string.workspace_empty_sessions))
                            state.previews.forEach { e -> WorkspaceRow(R.drawable.studio_play, e.name, size(e.bytes), { selected = e }, artwork = e.icon) }
                        }
                    }
                }
                if (!sessions && tab == 0) {
                    WorkspaceSection(R.string.common_profiles) {
                        Text("配置内容 · " + size(sample.configSizes.values.sum()), style = MaterialTheme.typography.titleSmall)
                        Text("按配置统计键值、组件布局及资源引用的逻辑大小。已计入数据库，原件与独立业务库分开统计。", style = MaterialTheme.typography.bodySmall)
                        Ranked(sample.configSizes,sample.configLabels,explain)
                    }
                    IconAccounting(sample)
                }
                group?.takeIf { detail.isEmpty() }?.let { kind ->
                    val rows = remember(sample, kind) { buckets[kind].orEmpty().sortedByDescending { it.value.allocated } }
                    WorkspaceDialog(onDismissRequest = { group = null }, title = { Text(stringResource(kind.label)) }, text = {
                        LazyColumn {
                            item {
                                if (kind == DiskGroup.Reference) Text(stringResource(R.string.agent_reference_metrics,
                                    size(sample.referenceApkBytes), sample.referenceQueries, sample.referenceElapsedMs))
                                if (kind == DiskGroup.Fonts) {
                                    Text(stringResource(R.string.resource_fonts, sample.fontFiles, size(sample.fontAllocated)))
                                    Text(stringResource(R.string.resource_font_basis), style = MaterialTheme.typography.bodySmall)
                                } else Text(stringResource(kind.note))
                                Text(stringResource(R.string.studio_disk_sample, size(totals.getValue(kind)), stamp(sample.finished)),
                                    style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(vertical = 6.dp))
                                Text(stringResource(R.string.workspace_paths), style = MaterialTheme.typography.titleSmall)
                            }
                            items(rows, key = { it.key }) { (path, disk) ->
                                val owner = if (kind == DiskGroup.Source) sample.owners[path.substringAfterLast('/')] else null
                                WorkspaceRow(R.drawable.studio_file, owner ?: path,
                                    if (owner != null) path else stringResource(R.string.workspace_logical, size(disk.logical)), {
                                    val metadata = listOfNotNull(disk.path, sizes(disk), stamp(disk.lastWrite),
                                        disk.note.takeIf { it.isNotEmpty() }, if (disk.note.isEmpty()) null else
                                            getString(R.string.resource_last_used, if (disk.lastUsed == 0L) "—" else stamp(disk.lastUsed)))
                                    explain(path, metadata.joinToString("\n"))
                                }, size(disk.allocated))
                            }
                        }
                    }, confirmButton = {
                        if (kind == DiskGroup.Fonts) TextButton(onClick = {
                            group = null
                            startActivity(Intent(this@ResourcesActivity, FontManagerActivity::class.java))
                        }) { Text(stringResource(R.string.font_manager)) }
                        if (kind == DiskGroup.Source) TextButton(onClick = { group = null; tab = 1 }) { Text(stringResource(R.string.studio_projects)) }
                    }, dismissButton = { Close { group = null } })
                }
                if (clearing) WorkspaceDialog(onDismissRequest = { clearing = false },
                    text = { Text(stringResource(R.string.resource_clear, size(cleanable))) },
                    confirmButton = { TextButton(onClick = { clearing = false; model.clear() }) { Text(stringResource(android.R.string.ok)) } },
                    dismissButton = { Close { clearing = false } })
            }
        }
        selected?.let { e -> WorkspaceDialog(onDismissRequest = { selected = null },
            text = { Text(stringResource(R.string.resource_end, e.name, size(e.bytes))) },
            confirmButton = { TextButton(onClick = { selected = null; model.stop(e) }) { Text(stringResource(R.string.ui_end_preview)) } },
            dismissButton = {
                Row {
                    val own = e.task.taskInfo?.id == taskId
                    TextButton(enabled = !own, onClick = { selected = null; runCatching { e.task.moveToFront() }.onFailure { model.refresh() } }) {
                        Text(stringResource(if (own) R.string.own_preview else R.string.workspace_session_open))
                    }
                    Close { selected = null }
                }
            }) }
        if (detail.isNotEmpty()) WorkspaceDialog(onDismissRequest = { detail = "" }, title = { Text(title) },
            text = {
                val build = sample?.disk?.get(title)?.takeIf { it.note.isNotEmpty() }
                val status by produceState<Int?>(null, build) {
                    value = build?.let { withContext(Dispatchers.IO) { ResourceSnapshot.buildStatus(this@ResourcesActivity, it) } }
                }
                val body = status?.let { detail + "\n" + stringResource(it) } ?: detail
                androidx.compose.foundation.text.selection.SelectionContainer { Text(body, Modifier.verticalScroll(rememberScrollState())) }
            },
            confirmButton = { Close { detail = "" } })
        if (picking) ProjectPicker(state)
    }

    @Composable private fun IconAccounting(sample: ResourceSnapshot) {
        val rows = sample.iconUsage
        WorkspaceSection(R.string.icon_database_detail) {
            Text(stringResource(R.string.icon_payload, rows.sumOf { it.count }, size(rows.sumOf { it.bytes })),
                style = MaterialTheme.typography.titleSmall)
            Text(stringResource(R.string.icon_payload_basis), color = MaterialTheme.colorScheme.onSurfaceVariant,
                style = MaterialTheme.typography.bodySmall)
            for ((project, entries) in rows.groupBy { it.project }) {
                HorizontalDivider(Modifier.padding(vertical = 8.dp))
                val projectName = if (project == CommonProfiles.OWNER) "共享资源与 Profile" else if (project == StudioSettings.AGENT) stringResource(R.string.studio_agent) else if (project == ProfileStore.BUILTIN) stringResource(R.string.ui_built_in_portrait_desktop) else sample.owners[project] ?: project
                Text(projectName, style = MaterialTheme.typography.titleSmall)
                for ((profile, sets) in entries.groupBy { it.profile }) {
                    val item = sets.first()
                    if (profile.isEmpty()) {
                        val agent = project == StudioSettings.AGENT
                        WorkspaceRow(if (agent) R.drawable.studio_spark else R.drawable.studio_grid, item.name,
                            stringResource(R.string.resource_exact_bytes, item.bytes), {
                                startActivity(if (agent) Intent(this@ResourcesActivity, ModelSettingsActivity::class.java)
                                    else Intent(this@ResourcesActivity, ManagerActivity::class.java).putExtra("project", project))
                            })
                        continue
                    }
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Text(item.name, Modifier.weight(1f), style = MaterialTheme.typography.labelLarge)
                        if (item.editable) TextButton(onClick = {
                            startActivity(IconManagerActivity.intent(this@ResourcesActivity, project, profile))
                        }) { Text(stringResource(R.string.icons_manager)); Glyph(R.drawable.studio_chev) }
                    }
                    for (set in sets) Row(Modifier.fillMaxWidth().padding(start = 8.dp, bottom = 4.dp)) {
                        Text(if (set.source == IconSets.SELECTION) stringResource(R.string.icons_rules) else set.source.removePrefix(IconSets.PREFIX),
                            Modifier.weight(1f), style = MaterialTheme.typography.bodySmall)
                        Text(stringResource(R.string.resource_exact_bytes, set.bytes), style = MaterialTheme.typography.bodySmall)
                    }
                }
            }
            if (rows.none { it.editable }) TextButton(onClick = { startActivity(Intent(this@ResourcesActivity, IconManagerActivity::class.java)) }) {
                Text(stringResource(R.string.icons_manager)); Glyph(R.drawable.studio_chev)
            }
        }
    }

    private fun sizes(disk: ResourceSnapshot.Disk) = getString(R.string.resource_exact_sizes, disk.logical, disk.allocated, disk.entries)

    @Composable
    private fun ResourceMetrics(sample: ResourceSnapshot, cleanable: Long, totals: Map<DiskGroup, Long>, history: List<Long>, about: () -> Unit, memory: () -> Unit, clear: () -> Unit) {
        BoxWithConstraints(Modifier.fillMaxWidth()) {
            val fontScale = LocalDensity.current.fontScale.coerceAtLeast(1f)
            val wide = maxWidth > 650.dp * fontScale
            val pairFits = maxWidth >= 200.dp * fontScale
            val labels = listOf(R.string.studio_storage, R.string.studio_pss, R.string.studio_cache)
            val values = listOf(size(sample.allocated), kb(sample.pss), size(cleanable))
            val notes = listOf(stringResource(R.string.resource_home_file_size, size(sample.logical)),
                stringResource(R.string.workspace_pss), stringResource(R.string.workspace_clear))
            val clicks = listOf(about, memory, clear)
            val metric: @Composable (Int, Modifier) -> Unit = { index, modifier ->
                Surface(onClick = clicks[index], modifier = modifier,
                        shape = RoundedCornerShape(if (wide) 15.dp else 11.dp), color = if (index == 0) colorResource(R.color.workspace_storage_surface) else MaterialTheme.colorScheme.surface,
                        contentColor = if (index == 0) colorResource(R.color.workspace_storage_text) else MaterialTheme.colorScheme.onSurface) {
                        Box(Modifier.heightIn(min = if (wide) 154.dp else 102.dp).padding(if (wide) 16.dp else 8.dp)) {
                            Column(Modifier.align(if (wide) Alignment.CenterStart else Alignment.TopStart)) {
                                if (wide && index > 0) Glyph(if (index == 1) R.drawable.studio_activity else R.drawable.studio_brush)
                                Text(stringResource(labels[index]), style = MaterialTheme.typography.labelMedium)
                                val quantity = values[index].trim().split(Regex("[\\s\\u00a0\\u202f]+"), limit = 2)
                                Text(androidx.compose.ui.text.buildAnnotatedString {
                                    append(quantity.first())
                                    if (quantity.size == 2) {
                                        append("\u00a0")
                                        pushStyle(androidx.compose.ui.text.SpanStyle(fontSize = if (wide) 15.sp else 12.sp, fontWeight = FontWeight.Normal))
                                        append(quantity.last())
                                        pop()
                                    }
                                }, fontSize = if (wide) 32.sp else 24.sp, fontWeight = FontWeight.SemiBold)
                                Text(notes[index], style = MaterialTheme.typography.labelSmall)
                            }
                            if (wide && index == 0) {
                                val colors = DiskGroup.entries.map { colorResource(it.color) }
                                Canvas(Modifier.align(Alignment.CenterEnd).size(52.dp).padding(4.dp)) {
                                    var angle = -90f
                                    totals.values.forEachIndexed { i, n ->
                                        val arc = 360f * n / maxOf(1, sample.allocated)
                                        drawArc(colors[i], angle, arc, false, style = Stroke(5.dp.toPx()))
                                        angle += arc
                                    }
                                }
                            }
                            if (index == 1 && history.size > 1) {
                                val ink = MaterialTheme.colorScheme.primary
                                Canvas(Modifier.align(Alignment.BottomEnd).width(if (wide) 65.dp else 36.dp).height(if (wide) 20.dp else 12.dp)) {
                                    val min = history.min()
                                    val range = history.max() - min
                                    val points = history.mapIndexed { i, p -> Offset(size.width * i / maxOf(1, history.lastIndex),
                                        if (range == 0L) size.height / 2 else size.height * (1f - (p - min).toFloat() / range)) }
                                    points.zipWithNext { a, b -> drawLine(ink, a, b, 2.dp.toPx()) }
                                    if (points.size == 1) drawCircle(ink, 2.dp.toPx(), points.first())
                                }
                            }
                        }
                    }
            }
            if (wide) {
                Row(Modifier.height(IntrinsicSize.Min), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    for (index in labels.indices) metric(index, Modifier.weight(if (index == 0) 1.65f else 1f).fillMaxHeight())
                }
            } else {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    metric(0, Modifier.fillMaxWidth())
                    if (pairFits) {
                        Row(Modifier.height(IntrinsicSize.Min), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            metric(1, Modifier.weight(1f).fillMaxHeight())
                            metric(2, Modifier.weight(1f).fillMaxHeight())
                        }
                    } else {
                        metric(1, Modifier.fillMaxWidth())
                        metric(2, Modifier.fillMaxWidth())
                    }
                }
            }
        }
    }

    @Composable
    private fun Ranked(bytes: Map<String, Long>, names: Map<String, String>, open: (String, String) -> Unit) {
        if (bytes.isEmpty()) Text(stringResource(R.string.studio_empty))
        bytes.entries.sortedByDescending { it.value }.forEach { (id, n) ->
            val name = names[id] ?: id
            WorkspaceRow(R.drawable.studio_folder, name, size(n), { open(name, id + "\n" + size(n)) })
        }
    }

    @Composable
    private fun ProjectPicker(state: ResourceState) {
        val choices by produceState<List<ShellProjects.Project>?>(null) { value = withContext(Dispatchers.IO) { ShellProjects(applicationContext).list() } }
        LaunchedEffect(choices) {
            if (choices?.isEmpty() == true) {
                picking = false
                startActivity(Intent(this@ResourcesActivity, ManagerActivity::class.java))
            }
        }
        WorkspaceDialog(onDismissRequest = { picking = false }, title = { Text(stringResource(R.string.studio_launch)) },
            text = { LazyColumn { items(choices.orEmpty()) { p ->
                val running = state.previews.any { it.project == p.id() }
                WorkspaceRow(R.drawable.studio_play, p.name(), if (running) stringResource(R.string.preview_in_use) else "", {
                    picking = false
                    startActivity(Intent(this@ResourcesActivity, ManagerActivity::class.java).putExtra("project", p.id()).putExtra("launchPreview", true))
                }, enabled = state.sample != null && !state.busy && !running)
            } } }, confirmButton = { Close { picking = false } })
    }

    companion object {
        private val heapNames = mapOf("summary.java-heap" to R.string.studio_java_heap, "summary.native-heap" to R.string.studio_native_heap,
            "summary.code" to R.string.studio_code, "summary.stack" to R.string.studio_stack, "summary.graphics" to R.string.studio_graphics,
            "summary.private-other" to R.string.studio_private_other, "summary.system" to R.string.studio_system_memory,
            "summary.total-pss" to R.string.studio_total_pss, "summary.total-swap" to R.string.studio_total_swap)
    }
}

@Composable
internal fun Close(action: () -> Unit) {
    TextButton(onClick = action) { Text(stringResource(android.R.string.cancel)) }
}

@Composable
internal fun ResourceTabs(tabs: List<Int>, selected: Int, onSelect: (Int) -> Unit) {
    Box(Modifier.fillMaxWidth().padding(vertical = 4.dp), contentAlignment = Alignment.Center) {
        Row(Modifier.horizontalScroll(rememberScrollState()).background(MaterialTheme.colorScheme.surfaceVariant,
            RoundedCornerShape(8.dp)).padding(3.dp)) {
            tabs.forEachIndexed { i, name ->
                Surface(onClick = { onSelect(i) }, color = if (selected == i) MaterialTheme.colorScheme.surface else Color.Transparent,
                    shape = RoundedCornerShape(6.dp)) {
                    Text(stringResource(name), Modifier.padding(horizontal = 9.dp, vertical = 9.dp),
                        fontSize = 12.sp, fontWeight = if (selected == i) FontWeight.Bold else FontWeight.Normal)
                }
            }
        }
    }
}

@Composable
internal fun DiskRow(kind: DiskGroup, value: String, ratio: Float, percentage: String, action: () -> Unit) {
    val ink = colorResource(kind.color)
    val wide = LocalConfiguration.current.screenWidthDp > 760
    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
    Row(Modifier.fillMaxWidth().clickable(onClick = action).heightIn(min = if (wide) 62.dp else 46.dp).padding(horizontal = 12.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(if (wide) 12.dp else 7.dp)) {
        Surface(color = ink.copy(alpha = .1f), contentColor = ink, shape = RoundedCornerShape(7.dp)) {
            Box(Modifier.size(if (wide) 34.dp else 28.dp), contentAlignment = Alignment.Center) { Glyph(kind.icon) }
        }
        Column(Modifier.weight(1f)) {
            Text(stringResource(kind.label), style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
            Text(stringResource(kind.note), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        if (wide) Box(Modifier.width(96.dp).height(4.dp).clip(RoundedCornerShape(2.dp)).background(MaterialTheme.colorScheme.surfaceVariant)) {
            Spacer(Modifier.fillMaxWidth(ratio.coerceIn(0f, 1f)).fillMaxHeight().background(ink))
        }
        Text(value, fontSize = 12.sp)
        Text(percentage, color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 11.sp)
        Icon(painterResource(R.drawable.studio_chev), null, Modifier.size(14.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}
