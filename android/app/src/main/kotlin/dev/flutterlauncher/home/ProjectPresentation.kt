package dev.flutterlauncher.home

import android.app.Activity
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable internal fun OriginHeading(title: String, origin: ShellOrigin?, wide: Boolean) {
    val headingStyle = MaterialTheme.typography.titleMedium.copy(fontSize = if (wide) 26.sp else 18.sp, fontWeight = FontWeight.Bold)
    val badgeStyle = MaterialTheme.typography.labelSmall
    val measure = rememberTextMeasurer()
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val density = androidx.compose.ui.platform.LocalDensity.current
        val width = with(density) { maxWidth.toPx() }
        val full = origin?.let { it.mode + " · " + it.name }.orEmpty()
        val fits = origin != null && measure.measure(title, headingStyle, maxLines = 1).size.width +
            measure.measure(full, badgeStyle, maxLines = 1).size.width + with(density) { 18.dp.toPx() } <= width
        val short = origin?.name.orEmpty().let { text ->
            val breaks = android.icu.text.BreakIterator.getCharacterInstance().apply { setText(text) }
            if (text.isEmpty()) "" else text.substring(0, breaks.next())
        }
        val label = if (fits) full else short
        val badgeWidth = with(density) { measure.measure(label, badgeStyle, maxLines = 1).size.width.toDp() } + 16.dp
        val titleWidth = (maxWidth - if (origin == null) 0.dp else badgeWidth + 4.dp).coerceAtLeast(1.dp)
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(title, Modifier.widthIn(max = titleWidth).semantics { heading() },
                style = headingStyle, maxLines = 1, overflow = TextOverflow.Ellipsis)
            if (origin != null) {
                val jit = origin.mode == "JIT"
                Text(label, Modifier.background(if (jit) MaterialTheme.colorScheme.tertiaryContainer else MaterialTheme.colorScheme.secondaryContainer,
                    RoundedCornerShape(6.dp)).padding(horizontal = 6.dp, vertical = 2.dp).clearAndSetSemantics { contentDescription = full },
                    color = if (jit) MaterialTheme.colorScheme.onTertiaryContainer else MaterialTheme.colorScheme.onSecondaryContainer,
                    style = badgeStyle, maxLines = 1)
            }
        }
    }
}

@Composable internal fun ProjectAgentSettings(activity: Activity, project: String) {
    var preview by remember(project) { mutableStateOf<Boolean?>(null) }
    var remote by remember(project) { mutableStateOf<Boolean?>(null) }
    var desktop by remember(project) { mutableStateOf<Boolean?>(null) }
    var saving by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf("") }
    val scope = rememberCoroutineScope()
    LaunchedEffect(project) {
        val flags = withContext(Dispatchers.IO) { ProfileStore(activity).use {
            Triple(StudioSettings.enabled(it,project,true), StudioSettings.enabled(it,project,false),
                StudioSettings.remoteGrant(it.readableDatabase,project) != null)
        } }
        preview = flags.first; desktop = flags.second; remote = flags.third
    }
    fun change(option: Int, enabled: Boolean) {
        error = ""
        saving = true
        scope.launch { try {
            withContext(Dispatchers.IO) {
                if (option == R.string.agent_remote_access) StudioSettings.setRemote(activity, project, enabled)
                else StudioSettings.setEnabled(activity, project, option == R.string.agent_preview_entry, enabled)
            }
            when (option) {
                R.string.agent_remote_access -> remote = enabled
                R.string.agent_preview_entry -> preview = enabled
                R.string.agent_desktop_entry -> desktop = enabled
            }
        } catch (cancel: kotlinx.coroutines.CancellationException) { throw cancel }
        catch (failure: Exception) { error = failure.localizedMessage.orEmpty() }
        finally { saving = false } }
    }
    var editing by androidx.compose.runtime.saveable.rememberSaveable(project) { mutableStateOf(false) }
    WorkspaceRow(R.drawable.studio_spark, stringResource(R.string.project_agent_entry),
        stringResource(R.string.project_agent_entry_note), { editing = true })
    if (editing) WorkspaceDialog(onDismissRequest = { editing = false },
        title = { Text(stringResource(R.string.project_agent_entry)) },
        text = { Column {
            Option(R.string.agent_preview_entry, preview == true, preview != null && !saving) { change(R.string.agent_preview_entry, it) }
            Option(R.string.agent_desktop_entry, desktop == true, desktop != null && !saving) { change(R.string.agent_desktop_entry, it) }
            if (project != ProfileStore.BUILTIN) {
                Option(R.string.agent_remote_access, remote == true, remote != null && !saving) { change(R.string.agent_remote_access, it) }
                Text(stringResource(R.string.agent_remote_note), Modifier.padding(horizontal = 12.dp),
                    style = MaterialTheme.typography.bodySmall)
            }
            if (error.isNotEmpty()) Text(error, color = MaterialTheme.colorScheme.error)
        } }, confirmButton = { TextButton(onClick = { editing = false }) { Text(stringResource(R.string.ui_done)) } })
}

@Composable internal fun ProjectIconSetting(activity: Activity, project: String, origin: ShellOrigin?) {
    var picking by androidx.compose.runtime.saveable.rememberSaveable(project) { mutableStateOf(false) }
    val art by produceState<android.graphics.Bitmap?>(null, project, picking) {
        if (!picking) value = withContext(Dispatchers.IO) { ProfileStore(activity).use { StudioSettings.art(it,project)?.bitmap() } }
    }
    WorkspaceRow(R.drawable.studio_grid, stringResource(R.string.project_icon), stringResource(R.string.project_icon_note), { picking = true }, artwork = art)
    if (picking) StudioIconPicker(project, origin) { picking = false }
}
