package dev.flutterlauncher.home

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.*
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModelProvider
import androidx.core.view.WindowCompat
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

class WallpaperActivity : ComponentActivity() {
    private val model by lazy { ViewModelProvider(this)[WallpaperState::class.java] }
    private val action get() = intent.getStringExtra("action") ?: "settings"
    private var pickerError by mutableIntStateOf(0)
    private val picker = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) model.importPhoto(uri) else if (action == "select") finish()
    }

    @Suppress("DEPRECATION")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val id = intent.getStringExtra("profile") ?: return finish()
        val project = intent.getStringExtra("project") ?: return finish()
        model.start(project, id, savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        window.statusBarColor = android.graphics.Color.TRANSPARENT
        window.navigationBarColor = android.graphics.Color.TRANSPARENT
        if (android.os.Build.VERSION.SDK_INT >= 29) {
            window.isStatusBarContrastEnforced = false
            window.isNavigationBarContrastEnforced = false
        }
        WindowCompat.getInsetsController(window, window.decorView).apply {
            isAppearanceLightStatusBars = false
            isAppearanceLightNavigationBars = resources.getBoolean(R.bool.studio_light_bars)
        }
        setContent {
            WorkspaceTheme {
                CompositionLocalProvider(LocalManagementDialogs provides true) { Editor(project, id) }
            }
        }
    }
    override fun onSaveInstanceState(outState: Bundle) { super.onSaveInstanceState(outState); model.snapshot(outState) }

    private fun pick() {
        try { picker.launch(arrayOf("image/*")) }
        catch (e: ActivityNotFoundException) { pickerError = R.string.ui_no_image_picker_available }
    }
    private fun closePublish() {
        model.choosing = false
        if (action == "publish") finish()
    }

    @Composable private fun Editor(project: String, profile: String) {
        val draft = model.draft
        var launched by rememberSaveable { mutableStateOf(false) }
        var target by rememberSaveable { mutableStateOf<String?>(null) }
        var menu by rememberSaveable { mutableStateOf(action != "settings") }
        var requested by remember { mutableStateOf(false) }
        var frame by remember { mutableStateOf<Bitmap?>(null) }
        val feedback = remember { SnackbarHostState() }
        LaunchedEffect(requested) {
            if (!requested) return@LaunchedEffect
            try {
                frame = withContext(Dispatchers.IO) {
                    WallpaperFrame.capture(this@WallpaperActivity, project, profile, intent.getBundleExtra(WallpaperFrame.ORIGIN))
                }
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) {
                feedback.showSnackbar(getString(R.string.wallpaper_frame_unavailable))
            } finally {
                requested = false
            }
        }
        LaunchedEffect(model.busy, draft) {
            if (!launched && draft != null && !model.busy) {
                launched = true
                if (action == "select") pick()
                if (action == "publish" && model.published == null && model.failureCode == null) model.checkPublish()
            }
        }
        LaunchedEffect(model.saved, model.published, model.failureCode) {
            val result = model.saved ?: model.published
            if (result != null) {
                setResult(RESULT_OK, Intent().putExtras(result))
                if (model.saved != null) finish()
            } else if (action == "publish" && model.failureCode != null) {
                setResult(RESULT_FIRST_USER, Intent().putExtra("error", model.failureCode).putExtra("message", model.message))
            }
        }
        val bars = WindowInsets.systemBars.union(WindowInsets.displayCutout)
        BoxWithConstraints(Modifier.fillMaxSize()) {
            val panelHeight = maxHeight * .60f
            if (draft != null && draft.mode() != "system") {
                model.picture?.let { picture ->
                    Image(picture.asImageBitmap(), stringResource(R.string.workspace_wall_preview),
                        Modifier.matchParentSize(), contentScale = ContentScale.Crop)
                }
            }
            frame?.let {
                Image(it.asImageBitmap(), stringResource(R.string.wallpaper_flutter_preview),
                    Modifier.matchParentSize(), contentScale = ContentScale.Fit)
            }
            Spacer(Modifier.align(Alignment.TopCenter).fillMaxWidth()
                .background(Brush.verticalGradient(listOf(Color.Black.copy(alpha = .56f), Color.Transparent)))
                .windowInsetsPadding(bars.only(WindowInsetsSides.Top)).height(64.dp))
            Row(Modifier.align(Alignment.TopCenter).fillMaxWidth()
                .windowInsetsPadding(bars.only(WindowInsetsSides.Top + WindowInsetsSides.Horizontal))
                .padding(horizontal = 14.dp, vertical = 6.dp),
                horizontalArrangement = Arrangement.SpaceBetween) {
                FilledIconButton(onClick = ::finish, colors = wallpaperIconColors()) {
                    Icon(painterResource(R.drawable.agent_back), stringResource(R.string.ui_back))
                }
                FilledIconToggleButton(checked = frame != null, enabled = !requested && draft != null,
                    onCheckedChange = { show ->
                        if (show) {
                            feedback.currentSnackbarData?.dismiss()
                            menu = false
                            requested = true
                        } else frame = null
                    }, colors = IconButtonDefaults.filledIconToggleButtonColors(
                        containerColor = Color.Black.copy(alpha = .60f), contentColor = Color.White,
                        checkedContainerColor = MaterialTheme.colorScheme.primary,
                        checkedContentColor = MaterialTheme.colorScheme.onPrimary)) {
                    if (requested) CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
                    else Icon(painterResource(R.drawable.wallpaper_preview),
                        stringResource(if (frame == null) R.string.wallpaper_flutter_preview else R.string.wallpaper_hide_flutter_preview))
                }
            }
            Column(Modifier.align(Alignment.BottomCenter).fillMaxWidth()) {
                SnackbarHost(feedback, Modifier.align(Alignment.CenterHorizontally)
                    .windowInsetsPadding(bars.only(WindowInsetsSides.Horizontal)))
                Surface(shape = RoundedCornerShape(topStart = 22.dp, topEnd = 22.dp),
                    tonalElevation = 4.dp, modifier = Modifier.fillMaxWidth()) {
                    Column(Modifier.windowInsetsPadding(bars.only(WindowInsetsSides.Bottom + WindowInsetsSides.Horizontal))) {
                        TextButton(onClick = { menu = !menu }, modifier = Modifier.fillMaxWidth()) {
                            Text(stringResource(R.string.wallpaper_activity_name))
                            Spacer(Modifier.width(8.dp))
                            Icon(painterResource(R.drawable.studio_chev), null,
                                Modifier.size(18.dp).rotate(if (menu) 90f else -90f))
                        }
                        if (menu) Column(Modifier.heightIn(max = panelHeight).fillMaxWidth()
                            .verticalScroll(rememberScrollState()).padding(start = 16.dp, end = 16.dp, bottom = 12.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    if (model.busy) LinearProgressIndicator(Modifier.fillMaxWidth())
                    if (model.message.isNotEmpty()) Text(model.message)
                    if (pickerError != 0) Text(stringResource(pickerError))
                    if (draft != null) {
                            if (action == "settings") FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                for ((mode, title) in listOf("system" to R.string.ui_system_wallpaper, "gradient" to R.string.ui_custom_gradient, "photo" to R.string.ui_local_image)) {
                                    FilterChip(draft.mode() == mode, {
                                        if (mode == "photo" && draft.asset() == null) pick() else model.update(draft.mode(mode))
                                    }, { Text(stringResource(title)) }, enabled = !model.busy)
                                }
                            }
                            if (action == "select" || action == "settings" && draft.mode() == "photo") {
                                OutlinedButton(onClick = ::pick, enabled = !model.busy) { Text(stringResource(R.string.ui_import_image)) }
                            }
                            if (draft.mode() == "photo" && action != "publish") {
                                val set = { x: Double, y: Double, zoom: Double, shade: Double ->
                                    model.update(WallpaperLayout("photo", draft.asset(), x, y, zoom, shade))
                                }
                                Adjustment(R.string.ui_horizontal_center, draft.x()) { set(it, draft.y(), draft.zoom(), draft.shade()) }
                                Adjustment(R.string.ui_vertical_center, draft.y()) { set(draft.x(), it, draft.zoom(), draft.shade()) }
                                Adjustment(R.string.ui_zoom, draft.zoom(), 1f..8f) { set(draft.x(), draft.y(), it, draft.shade()) }
                                Adjustment(R.string.ui_dark_overlay, draft.shade()) { set(draft.x(), draft.y(), draft.zoom(), it) }
                            }
                            if (action == "settings") OutlinedButton(onClick = {
                                try { startActivity(Intent(Intent.ACTION_SET_WALLPAPER)) }
                                catch (e: ActivityNotFoundException) { pickerError = R.string.ui_no_wallpaper_picker_available }
                            }) { Text(stringResource(R.string.ui_open_wallpaper_picker)) }
                        FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End)) {
                            if (action != "select") OutlinedButton(onClick = model::checkPublish, enabled = model.canPublish) { Text(stringResource(R.string.ui_set_system_wallpaper)) }
                            if (action != "publish") Button(onClick = model::save, enabled = !model.busy) { Text(stringResource(R.string.ui_save_to_profile)) }
                        }
                    }
                        }
                    }
                }
            }
        }
        val targets = mapOf("home" to R.string.ui_home_screen, "lock" to R.string.ui_lock_screen, "both" to R.string.ui_home_and_lock_screens)
        if (model.choosing && target == null) WorkspaceDialog(onDismissRequest = ::closePublish, title = { Text(stringResource(R.string.ui_wallpaper_destination)) },
            text = { Column { targets.forEach { (key, title) -> TextButton(onClick = { target = key; model.choosing = false }) { Text(stringResource(title)) } } } },
            confirmButton = {}, dismissButton = { TextButton(onClick = ::closePublish) { Text(stringResource(R.string.ui_cancel)) } })
        target?.let { chosen ->
            val cancel = { target = null; closePublish() }
            WorkspaceDialog(onDismissRequest = cancel, title = { Text(stringResource(R.string.ui_publish_system_wallpaper)) },
                text = { Column { Text(stringResource(targets.getValue(chosen))); Text(stringResource(R.string.ui_this_replaces_the_wallpaper_at_the_selected)) } },
                confirmButton = { Button(onClick = { target = null; model.publish(chosen) }) { Text(stringResource(R.string.ui_set_system_wallpaper)) } },
                dismissButton = { TextButton(onClick = cancel) { Text(stringResource(R.string.ui_cancel)) } })
        }
        model.published?.let { result ->
            val home = result.getBoolean("homeApplied")
            val lock = result.getBoolean("lockApplied")
            val where = when { home && lock -> R.string.ui_home_and_lock_screens; home -> R.string.ui_home_screen
                lock -> R.string.ui_lock_screen; else -> R.string.ui_location_not_reported }
            WorkspaceDialog(onDismissRequest = ::finish, text = { Text(stringResource(R.string.ui_applied_to) + stringResource(where)) },
                confirmButton = { Button(onClick = ::finish) { Text(stringResource(R.string.ui_done)) } })
        }
    }

    @Composable private fun wallpaperIconColors() = IconButtonDefaults.filledIconButtonColors(
        containerColor = Color.Black.copy(alpha = .60f), contentColor = Color.White)

    @Composable private fun Adjustment(title: Int, value: Double, range: ClosedFloatingPointRange<Float> = 0f..1f, change: (Double) -> Unit) {
        val label = stringResource(title)
        val locale = resources.configuration.locales[0]
        Text(stringResource(R.string.wallpaper_adjustment, label, String.format(locale, "%.2f", value)), style = MaterialTheme.typography.bodySmall)
        Slider(value.toFloat(), { change(it.toDouble()) }, Modifier.fillMaxWidth().semantics { contentDescription = label }, enabled = !model.busy, valueRange = range)
    }
    companion object {
        fun resultValues(bundle: android.os.Bundle) = bundle.keySet().associateWith(bundle::get)
        @JvmStatic fun intent(context: Context, project: String, profile: String, action: String): Intent =
            Intent(context, WallpaperActivity::class.java).putExtra("project", project).putExtra("profile", profile).putExtra("action", action)
    }
}
