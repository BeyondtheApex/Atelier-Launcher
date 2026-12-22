package dev.atelier.launcher

import android.app.Activity
import android.app.ActivityOptions
import android.widget.Toast
import dev.flutterlauncher.contract.PreviewExitGuard
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.clipRect
import dev.flutterlauncher.contract.RunnerPeer
import android.app.ActivityManager
import android.content.Intent
import android.widget.FrameLayout
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.*
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.LineBreak
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.*
import kotlinx.coroutines.launch

private enum class Destination(val label: Int, val icon: Int, val screen: Class<out Activity>) {
    Projects(R.string.ui_desktop_projects, R.drawable.studio_folder, ManagerActivity::class.java),
    Sessions(R.string.workspace_sessions, R.drawable.studio_play, ResourcesActivity::class.java),
    Processes(R.string.background_processes, R.drawable.studio_terminal, BackgroundProcessesActivity::class.java),
    Resources(R.string.resource_title, R.drawable.studio_activity, ResourcesActivity::class.java),
    Profiles(R.string.common_profiles, R.drawable.studio_sliders, ProfilesActivity::class.java),
    Remotes(R.string.remote_center, R.drawable.studio_git, RemoteActivity::class.java),
    Sources(R.string.source_manage, R.drawable.studio_folder, SourcePackagesActivity::class.java),
    Packages(R.string.workspace_packages, R.drawable.studio_box, PackagesActivity::class.java),
    Appearance(R.string.workspace_appearance, R.drawable.studio_brush, AppearanceActivity::class.java),
    Requests(R.string.workspace_requests, R.drawable.studio_bell, RuntimeRequestsActivity::class.java),
    Models(R.string.workspace_models, R.drawable.studio_sliders, ModelSettingsActivity::class.java);

    companion object {
        fun forActivity(activity: Activity) = when (activity) {
            is ResourcesActivity -> if (activity.intent.getBooleanExtra("previews", false)) Sessions else Resources
            is IconManagerActivity, is FontManagerActivity, is PaperLibraryActivity, is WallpaperActivity -> Appearance
            else -> entries.firstOrNull { it.screen.isInstance(activity) } ?: Projects
        }
    }
}

private data class HeaderAction(val icon: Int, val label: Int, val primary: Boolean, val run: Runnable)

internal class WorkspaceWindow(private val activity: Activity, private val showWallpaper: Boolean = false, content: @Composable () -> Unit) : FrameLayout(activity) {

    var confirmation by mutableStateOf<WorkspaceConfirmation?>(null)
        private set

    fun confirm(prompt: WorkspaceConfirmation) { confirmation = prompt }

    private val page = Destination.forActivity(activity)
    private val root = page.screen.isInstance(activity) && !activity.intent.hasExtra("project")
    private val taskInfo get() = activity.getSystemService(ActivityManager::class.java).appTasks
        .firstOrNull { it.taskInfo?.id == activity.taskId }?.taskInfo
    private val runnerEntry = taskInfo.let { info ->
        ShellOrigin.slot(info).isNotEmpty() || info?.baseIntent?.component?.packageName == RunnerPeer.RUNNER ||
            info?.baseIntent?.getBooleanExtra(RunnerPeer.MANAGER_ENTRY, false) == true ||
            activity.intent.getBooleanExtra(RunnerPeer.MANAGER_ENTRY, false)
    }
    private var heading by mutableStateOf(if (root) activity.getString(page.label) else activity.title.toString())
    private var intro by mutableStateOf("")
    private val actions = mutableStateListOf<HeaderAction>()
    val appearance get() = AgentOverlay.appearance(activity)
    private val agentVisible get() = appearance?.visible == true
    val desktopSetup = DesktopSetup(activity)
    var nested = false
    fun projects() = navigate(Destination.Projects)

    init {
        id = R.id.studio_workspace_window
        windows[activity] = Unit
        addView(ComposeView(activity).apply { setContent { WorkspaceTheme { CompositionLocalProvider(LocalManagementDialogs provides true) { Shell(content) } } } })
    }

    fun title(text: CharSequence) { heading = text.toString() }
    fun subtitle(text: CharSequence) { intro = text.toString() }
    fun subtitle(text: Int) = subtitle(activity.getString(text))
    fun action(icon: Int, label: Int, primary: Boolean, run: Runnable) { actions.add(HeaderAction(icon, label, primary, run)) }
    fun clearActions() = actions.clear()

    private fun navigate(to: Destination, drawer: Boolean = false) {
        if (activity.isFinishing) return
        val parent = Intent(activity, to.screen).putExtra("previews", to == Destination.Sessions)
            .putExtra(RunnerPeer.MANAGER_ENTRY, runnerEntry)
            .putExtra(FROM_DRAWER, drawer)
            .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP)
        activity.intent.getBundleExtra(WallpaperFrame.ORIGIN)?.let { parent.putExtra(WallpaperFrame.ORIGIN, it) }
        activity.startActivity(parent, ActivityOptions.makeCustomAnimation(activity, R.anim.workspace_in, R.anim.workspace_hold).toBundle())
        activity.finish()
    }

    private fun returnToDesktop() {
        val task = activity.getSystemService(ActivityManager::class.java).appTasks
            .firstOrNull { it.taskInfo?.id == activity.taskId }
        val info = task?.taskInfo
        val base = info?.baseActivity
        if (ShellOrigin.slot(info).isNotEmpty()) {
            windows.keys.filter { it.taskId == activity.taskId && !it.isDestroyed &&
                it !is JitPreparationActivity && it !is AotPreviewActivity }.forEach { it.finish() }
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
        val fromDrawer = rememberSaveable { mutableStateOf(activity.intent.getBooleanExtra(FROM_DRAWER, false)) }
        val drawer = rememberDrawerState(if (fromDrawer.value) DrawerValue.Open else DrawerValue.Closed)
        val scope = rememberCoroutineScope()
        var openingDrawer by remember { mutableStateOf(false) }
        fun drawerVisible() = openingDrawer || drawer.isOpen || drawer.targetValue == DrawerValue.Open
        fun closeDrawer() { scope.launch { drawer.close() } }
        val exit = remember { PreviewExitGuard(activity, R.string.workspace_exit) }
        fun leave() {
            exit.reset()
            if (ShellOrigin.slot(taskInfo).isNotEmpty()) returnToDesktop()
            else desktopSetup.beforeLeaving(proceed = ::returnToDesktop)
        }
        DisposableEffect(Unit) {
            val observer = androidx.lifecycle.LifecycleEventObserver { _, event ->
                if (event == androidx.lifecycle.Lifecycle.Event.ON_PAUSE) exit.reset()
            }
            val lifecycle = (activity as? androidx.lifecycle.LifecycleOwner)?.lifecycle
            lifecycle?.addObserver(observer)
            onDispose { lifecycle?.removeObserver(observer); exit.reset() }
        }
        BackHandler(enabled = root) { exit.back(::leave) }
        val pageBackground = if (showWallpaper) Modifier else Modifier.background(MaterialTheme.colorScheme.background)
        val bars = WindowInsets.systemBars.union(WindowInsets.displayCutout)
        BoxWithConstraints(Modifier.fillMaxSize().then(pageBackground)) {
            val wide = maxWidth > 760.dp
            LaunchedEffect(wide) {
                if (fromDrawer.value) {
                    fromDrawer.value = false
                    // The incoming window draws the same open drawer over its first frame.
                    if (!wide) {
                        withFrameNanos { }
                        withFrameNanos { }
                    }
                    drawer.close()
                }
            }
            val extraWidth = 132.dp * (LocalDensity.current.fontScale - 1f).coerceIn(0f, 1f)
            val railWidth = ((if (maxWidth <= 1020.dp) 181.dp else 220.dp) + extraWidth)
                .coerceAtMost(maxWidth / 3f)
            val drawerWidth = minOf(236.dp + extraWidth, 360.dp, (maxWidth - 48.dp).coerceAtLeast(0.dp))
            val body: @Composable () -> Unit = {
                Row(Modifier.windowInsetsPadding(bars.only(WindowInsetsSides.Horizontal))) {
                    if (wide) Navigation(railWidth, bars.only(WindowInsetsSides.Vertical), false) {}
                    Box(Modifier.weight(1f).fillMaxHeight().windowInsetsPadding(bars.only(WindowInsetsSides.Bottom))) {
                        Column(Modifier.fillMaxSize()) {
                            if (wide) Row(Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.surface)
                                .windowInsetsPadding(bars.only(WindowInsetsSides.Top)).padding(horizontal = 24.dp).height(56.dp),
                                verticalAlignment = Alignment.CenterVertically) {
                                Glyph(R.drawable.studio_grid)
                                Text(stringResource(R.string.workspace_workbench), Modifier.padding(horizontal = 8.dp))
                                Glyph(R.drawable.studio_chev)
                                Text(stringResource(page.label), Modifier.weight(1f).padding(start = 8.dp))
                                Text(stringResource(R.string.workspace_local))
                            }
                            Row(Modifier.fillMaxWidth().background(if (wide) MaterialTheme.colorScheme.background else MaterialTheme.colorScheme.surface)
                                .then(if (runnerEntry || appearance?.origin?.preview == true) Modifier.runnerStripes() else Modifier)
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
                                actions.forEach { entry ->
                                    if (wide) {
                                        val title: @Composable RowScope.() -> Unit = {
                                            Glyph(entry.icon)
                                            Spacer(Modifier.width(6.dp))
                                            Text(stringResource(entry.label))
                                        }
                                        val shape = RoundedCornerShape(8.dp)
                                        if (entry.primary) Button(onClick = entry.run::run, shape = shape, contentPadding = PaddingValues(horizontal = 12.dp), content = title)
                                        else OutlinedButton(onClick = entry.run::run, shape = shape, contentPadding = PaddingValues(horizontal = 10.dp),
                                            modifier = Modifier.semantics { contentDescription = activity.getString(entry.label) }, content = title)
                                    } else IconAction(entry.icon, entry.label, entry.primary, entry.run::run)
                                }
                            }
                            HorizontalDivider()
                            Box(Modifier.weight(1f).fillMaxWidth().padding(horizontal = if (wide && !showWallpaper) 18.dp else 0.dp)) { content() }
                        }
                        if (activity !is JitPreparationActivity && activity !is AotPreviewActivity) DesktopExit(Modifier.align(Alignment.BottomStart).padding(start = 12.dp, bottom = 12.dp), ::leave)
                    }
                }
            }
            if (wide) body() else ModalNavigationDrawer(drawerState = drawer, drawerContent = {
                ModalDrawerSheet(
                    modifier = Modifier.width(drawerWidth),
                    drawerContainerColor = colorResource(R.color.workspace_rail),
                    windowInsets = WindowInsets(0, 0, 0, 0)
                ) { Navigation(drawerWidth, bars, true, ::closeDrawer) }
            }) { body() }
            BackHandler(enabled = !wide && drawerVisible(), onBack = ::closeDrawer)
        }
        desktopSetup.Dialog()
        confirmation?.let { prompt ->
            val cancel = { confirmation = null; prompt.cancel() }
            WorkspaceDialog(onDismissRequest = cancel, title = { Text(prompt.title) },
                text = { Text(prompt.message, Modifier.verticalScroll(rememberScrollState())) },
                confirmButton = { TextButton(onClick = { confirmation = null; prompt.accept() }) { Text(stringResource(prompt.yes)) } },
                dismissButton = { TextButton(onClick = cancel) { Text(stringResource(prompt.no)) } })
        }
    }

    @Composable
    private fun Navigation(width: Dp, insets: WindowInsets, modal: Boolean, close: () -> Unit) {
        BoxWithConstraints(Modifier.width(width).fillMaxHeight().background(colorResource(R.color.workspace_rail))
            .windowInsetsPadding(insets).padding(10.dp)) {
            NavigationContent(maxHeight < 480.dp, modal, close)
        }
    }

    @Composable
    private fun NavigationContent(compact: Boolean, modal: Boolean, close: () -> Unit) {
        Column(Modifier.fillMaxSize()) {
            if (!compact) Row(Modifier.heightIn(min = 58.dp).padding(vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                Glyph(R.drawable.studio_layers)
                Text(stringResource(R.string.workspace_brand), Modifier.weight(1f).padding(start = 8.dp),
                    style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
            }
            Column(Modifier.weight(1f).verticalScroll(rememberScrollState())) {
                Destination.entries.forEach { dest ->
                    NavItem(dest.icon, dest.label, dest == page) {
                        if (dest == page && root && !nested) close()
                        else navigate(dest, modal)
                    }
                }
            }
            HorizontalDivider()
            appearance?.origin?.let { NavigationSource(it.description(activity), compact) }
            var expanded by rememberSaveable { mutableStateOf(false) }
            val showAgent = agentVisible
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                if (showAgent) Box(Modifier.weight(1f)) {
                    NavItem(R.drawable.studio_spark, R.string.workspace_agent, false, appearance?.agent) {
                        close()
                        AgentOverlay.open(activity, null)
                    }
                }
                val label = stringResource(R.string.workspace_quick_actions)
                val state = stringResource(if (expanded) R.string.preview_expanded else R.string.preview_collapsed)
                val angle by animateFloatAsState(if (expanded) -90f else 90f, label = "Quick actions")
                Surface(onClick = { expanded = !expanded }, shape = RoundedCornerShape(8.dp),
                    color = Color.Transparent, modifier = Modifier.semantics { stateDescription = state }) {
                    Row(Modifier.sizeIn(minWidth = 48.dp, minHeight = 48.dp).padding(horizontal = 12.dp),
                        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.Center) {
                        if (!showAgent) Text(label, Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
                        Icon(painterResource(R.drawable.studio_chev), if (showAgent) label else null,
                            Modifier.size(20.dp).rotate(angle))
                    }
                }
            }
            fun runAction(action: () -> Unit) {
                expanded = false
                close()
                action()
            }
            fun chooseHome() = runAction { desktopSetup.chooseHome() }
            fun openWallpaper() = runAction { desktopSetup.chooseWallpaper() }
            fun addTile() = runAction { ManagerTileService.request(activity) }
            AnimatedVisibility(visible = expanded) {
                if (compact) {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly) {
                        IconAction(R.drawable.studio_layers, R.string.manager_tile_add, act = ::addTile)
                        IconAction(R.drawable.studio_grid, R.string.ui_choose_default_launcher, act = ::chooseHome)
                        IconAction(R.drawable.studio_brush, R.string.open_wallpaper, act = ::openWallpaper)
                    }
                } else {
                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        NavigationButton(R.string.manager_tile_add, ::addTile)
                        NavigationButton(R.string.ui_choose_default_launcher, ::chooseHome)
                        NavigationButton(R.string.open_wallpaper, ::openWallpaper)
                    }
                }
            }
        }
    }

    private companion object {
        const val FROM_DRAWER = "workspace.fromDrawer"
        // Only finish management pages in this task. The runner window underneath owns the live VM.
        val windows = java.util.WeakHashMap<Activity, Unit>()
    }
}

private fun Modifier.runnerStripes() = drawBehind {
    val step = 30.dp.toPx()
    clipRect {
        var x = 0f
        while (x < size.width + size.height + step) {
            drawLine(Color(0x32FFB000), Offset(x, 0f), Offset(x - size.height, size.height), 10.dp.toPx())
            drawLine(Color(0x11000000), Offset(x + step / 2, 0f), Offset(x + step / 2 - size.height, size.height), 10.dp.toPx())
            x += step
        }
    }
}

@Composable
private fun DesktopExit(modifier: Modifier, leave: () -> Unit) {
    val context = androidx.compose.ui.platform.LocalContext.current
    val label = stringResource(R.string.workspace_hold_exit)
    val ink = MaterialTheme.colorScheme.onSurface
    Surface(modifier, shape = androidx.compose.foundation.shape.CircleShape, shadowElevation = 4.dp,
        color = MaterialTheme.colorScheme.surfaceContainerHigh) {
        Canvas(Modifier.size(48.dp).semantics { contentDescription = label }.combinedClickable(
            role = Role.Button, onLongClickLabel = label, onLongClick = leave,
            onClick = { Toast.makeText(context, label, Toast.LENGTH_SHORT).show() }
        )) {
            val delta = 7.dp.toPx()
            for (sign in -1..1 step 2) {
                val offset = Offset(delta, sign * delta)
                drawLine(ink, center - offset, center + offset, 2.dp.toPx(), StrokeCap.Round)
            }
        }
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
private fun NavigationSource(description: String, compact: Boolean) {
    val label = stringResource(R.string.studio_request_source)
    var expanded by remember { mutableStateOf(false) }
    Row(Modifier.fillMaxWidth().clickable(role = Role.Button) { expanded = true }
        .heightIn(min = 48.dp).padding(horizontal = 12.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically) {
        Text("$label · $description", Modifier.weight(1f), style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = if (compact) 1 else 2,
            overflow = TextOverflow.Ellipsis)
        Glyph(R.drawable.studio_info)
    }
    if (expanded) WorkspaceDialog(onDismissRequest = { expanded = false },
        title = { Text(label) },
        text = { Text(description, Modifier.verticalScroll(rememberScrollState())) },
        confirmButton = { TextButton(onClick = { expanded = false }) { Text(stringResource(R.string.ui_close)) } })
}

@Composable
private fun NavigationButton(label: Int, act: () -> Unit) {
    OutlinedButton(act, Modifier.fillMaxWidth(), contentPadding = PaddingValues(8.dp)) {
        Text(stringResource(label), textAlign = TextAlign.Center,
            style = MaterialTheme.typography.labelLarge.copy(lineBreak = LineBreak.Heading))
    }
}

@Composable
private fun NavItem(icon: Int, label: Int, active: Boolean, artwork: android.graphics.Bitmap? = null, act: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    Surface(onClick = act, color = if (active) colors.primaryContainer else androidx.compose.ui.graphics.Color.Transparent,
        shape = RoundedCornerShape(8.dp), modifier = Modifier.fillMaxWidth().semantics { selected = active }) {
        Row(Modifier.heightIn(min = 48.dp).padding(horizontal = 12.dp, vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
            StudioGlyph(artwork,icon)
            Text(stringResource(label), Modifier.padding(start = 10.dp), style = MaterialTheme.typography.bodyMedium)
        }
    }
}
