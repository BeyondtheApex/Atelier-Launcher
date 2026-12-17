package dev.flutterlauncher.home

import android.app.Activity
import android.app.ActivityManager
import android.content.Intent
import android.widget.FrameLayout
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.res.*
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private enum class Destination(val label: Int, val icon: Int, val screen: Class<out Activity>) {
    Projects(R.string.ui_desktop_projects, R.drawable.studio_folder, ManagerActivity::class.java),
    Sessions(R.string.workspace_sessions, R.drawable.studio_play, ResourcesActivity::class.java),
    Processes(R.string.background_processes, R.drawable.studio_terminal, BackgroundProcessesActivity::class.java),
    Resources(R.string.resource_title, R.drawable.studio_activity, ResourcesActivity::class.java),
    Backups(R.string.ui_backup_center, R.drawable.studio_archive, BackupsActivity::class.java),
    Packages(R.string.workspace_packages, R.drawable.studio_box, PackagesActivity::class.java),
    Appearance(R.string.workspace_appearance, R.drawable.studio_brush, AppearanceActivity::class.java),
    Requests(R.string.workspace_requests, R.drawable.studio_bell, RuntimeRequestsActivity::class.java),
    Models(R.string.workspace_models, R.drawable.studio_sliders, ModelSettingsActivity::class.java);

    companion object {
        fun forActivity(activity: Activity) = when (activity) {
            is ResourcesActivity -> if (activity.intent.getBooleanExtra("previews", false)) Sessions else Resources
            is IconManagerActivity, is FontManagerActivity, is WallpaperActivity -> Appearance
            else -> entries.firstOrNull { it.screen.isInstance(activity) } ?: Projects
        }
    }
}

private data class HeaderAction(val icon: Int, val label: Int, val primary: Boolean, val run: Runnable, val overflow: Boolean = false)
private data class SearchHit(val name: String, val open: () -> Unit)

internal class WorkspaceWindow(private val activity: Activity, private val showWallpaper: Boolean = false, content: @Composable () -> Unit) : FrameLayout(activity) {

    var confirmation by mutableStateOf<WorkspaceConfirmation?>(null)
        private set

    fun confirm(prompt: WorkspaceConfirmation) { confirmation = prompt }

    private val page = Destination.forActivity(activity)
    private val root = page.screen.isInstance(activity) && !activity.intent.hasExtra("project")
    private var heading by mutableStateOf(if (root) activity.getString(page.label) else activity.title.toString())
    private var intro by mutableStateOf("")
    private val actions = mutableStateListOf<HeaderAction>()
    val appearance get() = AgentOverlay.appearance(activity)
    private val agentVisible get() = appearance?.visible == true
    fun projects() = navigate(Destination.Projects)

    init {
        id = R.id.studio_workspace_window
        if (!root && activity !is ModelSettingsActivity) addBack(activity::finish)
        addView(ComposeView(activity).apply { setContent { WorkspaceTheme { CompositionLocalProvider(LocalManagementDialogs provides true) { Shell(content) } } } })
    }

    fun title(text: CharSequence) { heading = text.toString() }
    fun subtitle(text: CharSequence) { intro = text.toString() }
    fun subtitle(text: Int) = subtitle(activity.getString(text))
    fun action(icon: Int, label: Int, primary: Boolean, run: Runnable) { actions.add(HeaderAction(icon, label, primary, run)) }
    fun menuAction(icon: Int, label: Int, run: Runnable) { actions.add(HeaderAction(icon, label, false, run, true)) }
    fun addBack(run: Runnable) = action(R.drawable.agent_back, R.string.ui_back, false, run)
    fun clearActions() = actions.clear()

    private fun navigate(to: Destination, child: Intent? = null) {
        if (root && to == page && actions.none { it.label == R.string.ui_back }) {
            if (child != null) activity.startActivity(child)
            return
        }
        val parent = Intent(activity, to.screen).putExtra("previews", to == Destination.Sessions)
            .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP)
        activity.intent.getBundleExtra(WallpaperFrame.ORIGIN)?.let { parent.putExtra(WallpaperFrame.ORIGIN, it) }
        if (child == null) activity.startActivity(parent) else activity.startActivities(arrayOf(parent, child))
        activity.finish()
    }

    private fun returnToDesktop() {
        val task = activity.getSystemService(ActivityManager::class.java).appTasks
            .firstOrNull { it.taskInfo?.id == activity.taskId }
        val info = task?.taskInfo
        val base = info?.baseActivity
        if (ShellOrigin.slot(info).isNotEmpty()) {
            activity.finish()
            return
        }
        if (base?.className == HomeActivity::class.java.name) {
            activity.startActivity(Intent().setComponent(base)
                .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP))
        } else {
            activity.startActivity(HomeActivity.homeIntent(activity))
            if (base?.packageName == activity.packageName) task.finishAndRemoveTask() else activity.finish()
        }
    }

    @Composable
    private fun Shell(content: @Composable () -> Unit) {
        val drawer = rememberDrawerState(DrawerValue.Closed)
        val scope = rememberCoroutineScope()
        var openingDrawer by remember { mutableStateOf(false) }
        fun drawerVisible() = openingDrawer || drawer.isOpen || drawer.targetValue == DrawerValue.Open
        fun closeDrawer() { scope.launch { drawer.close() } }
        var search by rememberSaveable { mutableStateOf(false) }
        BackHandler(enabled = root) { if (drawerVisible()) closeDrawer() else returnToDesktop() }
        val pageBackground = if (showWallpaper) Modifier else Modifier.background(MaterialTheme.colorScheme.background)
        val bars = WindowInsets.systemBars.union(WindowInsets.displayCutout)
        BoxWithConstraints(Modifier.fillMaxSize().then(pageBackground)) {
            val wide = maxWidth > 760.dp
            val railWidth = if (maxWidth <= 1020.dp) 181.dp else 220.dp
            val body: @Composable () -> Unit = {
                Row(Modifier.windowInsetsPadding(bars.only(WindowInsetsSides.Horizontal))) {
                    if (wide) Navigation(railWidth, bars.only(WindowInsetsSides.Vertical)) {}
                    Column(Modifier.fillMaxSize().windowInsetsPadding(bars.only(WindowInsetsSides.Bottom))) {
                        if (wide) Row(Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.surface)
                            .windowInsetsPadding(bars.only(WindowInsetsSides.Top)).padding(horizontal = 24.dp).height(56.dp),
                            verticalAlignment = Alignment.CenterVertically) {
                            Glyph(R.drawable.studio_grid)
                            Text(stringResource(R.string.workspace_workbench), Modifier.padding(horizontal = 8.dp))
                            Glyph(R.drawable.studio_chev)
                            Text(stringResource(page.label), Modifier.weight(1f).padding(start = 8.dp))
                            IconAction(R.drawable.studio_search, R.string.workspace_search) { search = true }
                            Text(stringResource(R.string.workspace_local))
                        }
                        Row(Modifier.fillMaxWidth().background(if (wide) MaterialTheme.colorScheme.background else MaterialTheme.colorScheme.surface)
                            .then(if (wide) Modifier else Modifier.windowInsetsPadding(bars.only(WindowInsetsSides.Top)))
                            .padding(horizontal = if (wide) 24.dp else 12.dp, vertical = if (wide) 23.dp else 3.dp),
                            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(if (wide) 8.dp else 4.dp)) {
                            if (!wide) IconAction(R.drawable.studio_menu, R.string.workspace_navigation) {
                                openingDrawer = true
                                scope.launch { try { drawer.open() } finally { openingDrawer = false } }
                            }
                            Column(Modifier.weight(1f)) {
                                OriginHeading(heading, appearance?.origin, wide)
                                if (intro.isNotEmpty()) Text(intro, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            }
                            val buttons = actions.filterNot { it.overflow }
                            val compactActions = if (wide || buttons.size <= 1) buttons else listOf(buttons.firstOrNull { it.primary } ?: buttons.first())
                            compactActions.forEach { entry ->
                                if (wide && entry.label != R.string.ui_back) {
                                    val title: @Composable RowScope.() -> Unit = {
                                        Glyph(entry.icon)
                                        if (entry.label != R.string.workspace_project_settings) {
                                            Spacer(Modifier.width(6.dp))
                                            Text(stringResource(entry.label))
                                        }
                                    }
                                    val shape = RoundedCornerShape(8.dp)
                                    if (entry.primary) Button(onClick = entry.run::run, shape = shape, contentPadding = PaddingValues(horizontal = 12.dp), content = title)
                                    else OutlinedButton(onClick = entry.run::run, shape = shape, contentPadding = PaddingValues(horizontal = 10.dp),
                                        modifier = Modifier.semantics { contentDescription = activity.getString(entry.label) }, content = title)
                                } else IconAction(entry.icon, entry.label, entry.primary, entry.run::run)
                            }
                            if (actions.any { it !in compactActions }) {
                                var menu by remember { mutableStateOf(false) }
                                Box {
                                    IconAction(R.drawable.studio_more, R.string.ui_more) { menu = true }
                                    DropdownMenu(menu, { menu = false }) {
                                        DropdownMenuItem(text = { Text(stringResource(R.string.workspace_search)) },
                                            leadingIcon = { Glyph(R.drawable.studio_search) }, onClick = { menu = false; search = true })
                                        actions.filterNot { it in compactActions }.forEach { action ->
                                            DropdownMenuItem(text = { Text(stringResource(action.label)) }, leadingIcon = { Glyph(action.icon) },
                                                onClick = { menu = false; action.run.run() })
                                        }
                                    }
                                }
                            } else if (!wide) IconAction(R.drawable.studio_search, R.string.workspace_search) { search = true }
                        }
                        HorizontalDivider()
                        Box(Modifier.weight(1f).fillMaxWidth().padding(horizontal = if (wide && !showWallpaper) 18.dp else 0.dp)) { content() }
                    }
                }
            }
            if (wide) body() else ModalNavigationDrawer(drawerState = drawer, drawerContent = {
                ModalDrawerSheet(
                    modifier = Modifier.width(236.dp),
                    drawerContainerColor = colorResource(R.color.workspace_rail),
                    windowInsets = WindowInsets(0, 0, 0, 0)
                ) { Navigation(236.dp, bars, ::closeDrawer) }
            }) { body() }
            BackHandler(enabled = !wide && drawerVisible(), onBack = ::closeDrawer)
        }
        if (search) Search { search = false }
        confirmation?.let { prompt ->
            val cancel = { confirmation = null; prompt.cancel() }
            WorkspaceDialog(onDismissRequest = cancel, title = { Text(prompt.title) },
                text = { Text(prompt.message, Modifier.verticalScroll(rememberScrollState())) },
                confirmButton = { TextButton(onClick = { confirmation = null; prompt.accept() }) { Text(stringResource(prompt.yes)) } },
                dismissButton = { TextButton(onClick = cancel) { Text(stringResource(prompt.no)) } })
        }
    }

    @Composable
    private fun Navigation(width: Dp, insets: WindowInsets, close: () -> Unit) {
        Column(Modifier.width(width).fillMaxHeight().background(colorResource(R.color.workspace_rail))
            .windowInsetsPadding(insets).padding(10.dp)) {
            Row(Modifier.heightIn(min = 58.dp).padding(vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                Glyph(R.drawable.studio_layers)
                Text(stringResource(R.string.workspace_brand), Modifier.weight(1f).padding(start = 8.dp), fontWeight = FontWeight.Bold)
            }
            Column(Modifier.weight(1f).verticalScroll(rememberScrollState())) {
                Destination.entries.forEach { dest ->
                    if (dest == Destination.Projects || dest == Destination.Packages) {
                        val group = if (dest == Destination.Projects) R.string.workspace_workspace else R.string.ui_tools_and_settings
                        Text(stringResource(group), Modifier.padding(start = 12.dp, top = 12.dp, bottom = 4.dp), style = MaterialTheme.typography.labelSmall)
                    }
                    NavItem(dest.icon, dest.label, dest == page) { close(); navigate(dest) }
                }
            }
            appearance?.origin?.let { origin ->
                Text(stringResource(R.string.studio_request_source) + " · " + origin.description(activity), Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                    style = MaterialTheme.typography.labelSmall)
            }
            if (agentVisible) NavItem(R.drawable.studio_spark, R.string.workspace_agent, false, appearance?.agent) { close(); AgentOverlay.open(activity, null) }
        }
    }

    @Composable
    private fun Search(close: () -> Unit) {
        var query by rememberSaveable { mutableStateOf("") }
        val projects = produceState(emptyList<SearchHit>()) {
            val items = withContext(Dispatchers.IO) { ShellProjects(activity.applicationContext).list() }
            value = (listOf(activity.getString(R.string.ui_built_in_portrait_desktop) to ProfileStore.BUILTIN) + items.map { it.name() to it.id() }).map { (name, id) ->
                SearchHit(name) { navigate(Destination.Projects, Intent(activity, ManagerActivity::class.java).putExtra("project", id)) }
            }
        }
        val all = Destination.entries.map { SearchHit(activity.getString(it.label)) { navigate(it) } } +
            SearchHit(activity.getString(R.string.icons_manager)) { navigate(Destination.Appearance, Intent(activity, IconManagerActivity::class.java)) } +
            SearchHit(activity.getString(R.string.font_manager)) { navigate(Destination.Appearance, Intent(activity, FontManagerActivity::class.java)) } +
            (if (agentVisible) listOf(SearchHit(activity.getString(R.string.workspace_agent)) { AgentOverlay.open(activity, null) }) else emptyList()) + projects.value
        val hits = all.filter { it.name.contains(query.trim(), ignoreCase = true) }
        WorkspaceDialog(onDismissRequest = close, title = { Text(stringResource(R.string.workspace_search)) }, text = {
            Column {
                OutlinedTextField(query, { query = it }, singleLine = true, label = { Text(stringResource(R.string.workspace_search_hint)) })
                LazyColumn(Modifier.heightIn(max = 280.dp)) {
                    items(hits) { hit -> TextButton(onClick = { close(); hit.open() }) { Text(hit.name) } }
                    if (hits.isEmpty()) item { Text(stringResource(R.string.workspace_no_matches)) }
                }
            }
        }, confirmButton = { TextButton(onClick = close) { Text(stringResource(android.R.string.cancel)) } })
    }
}

@Composable
internal fun Glyph(icon: Int) = Icon(painterResource(icon), null, modifier = Modifier.size(20.dp))

@Composable
private fun IconAction(icon: Int, label: Int, primary: Boolean = false, act: () -> Unit) {
    IconButton(onClick = act, modifier = Modifier.size(48.dp)) {
        Box(Modifier.size(30.dp).background(if (primary) MaterialTheme.colorScheme.primaryContainer
            else androidx.compose.ui.graphics.Color.Transparent, RoundedCornerShape(8.dp)), contentAlignment = Alignment.Center) {
            Icon(painterResource(icon), stringResource(label), modifier = Modifier.size(17.dp))
        }
    }
}

@Composable
private fun NavItem(icon: Int, label: Int, active: Boolean, artwork: android.graphics.Bitmap? = null, act: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    Surface(onClick = act, color = if (active) colors.primaryContainer else androidx.compose.ui.graphics.Color.Transparent,
        shape = RoundedCornerShape(8.dp), modifier = Modifier.fillMaxWidth().semantics { selected = active }) {
        Row(Modifier.heightIn(min = 44.dp).padding(horizontal = 12.dp), verticalAlignment = Alignment.CenterVertically) {
            StudioGlyph(artwork,icon)
            Text(stringResource(label), Modifier.padding(start = 10.dp), style = MaterialTheme.typography.bodyMedium)
        }
    }
}
