package dev.flutterlauncher.home

import androidx.compose.foundation.clickable
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import android.app.Activity
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp

/** Transparent host for dialogs that need the Home UID and the current preview session. */
abstract class PreviewToolsHost : ComponentActivity() {
    private var agent: AgentPanel? = null

    internal fun showAgent(root: Activity): Boolean {
        if (intent.action != ACTION_AGENT) return false
        val project = requireNotNull(root.intent.getStringExtra("project"))
        if (!ProfileStore(this).use { StudioSettings.enabled(it, project, true) }) {
            finish()
            return true
        }
        val mode = if (root is AotPreviewActivity) AgentOverlay.Mode.AOT else AgentOverlay.Mode.JIT
        agent = AgentPanel(this, AgentOverlay.scope(this, project, root.intent.getStringExtra("draft"), mode), ::finish)
        agent?.open()
        return true
    }

    override fun onDestroy() {
        agent?.close()
        super.onDestroy()
    }

    companion object { internal const val ACTION_AGENT = "dev.flutterlauncher.home.PREVIEW_AGENT" }
}

@Composable
internal fun PreviewToolsMenu(activity: PreviewToolsHost, queries: PreviewQuerySession, actions: @Composable () -> Unit = {}) {
    val tabs = remember(queries) { LayerTabs(activity, queries) }
    var sources by rememberSaveable { mutableStateOf(false) }
    var expanded by rememberSaveable { mutableStateOf<Int?>(null) }
    var confirming by rememberSaveable { mutableStateOf(false) }
    var sessionAction by rememberSaveable { mutableStateOf<Int?>(null) }
    fun expand(section: Int?) {
        expanded = section
        confirming = false
    }
    val close: () -> Unit = {
        when {
            confirming -> confirming = false
            expanded != null -> expand(null)
            tabs.adding -> tabs.adding = false
            sources -> sources = false
            else -> activity.finish()
        }
    }
    if (sessionAction != null) {
        PreviewSessionConfirmation(activity, queries.owner, requireNotNull(sessionAction)) { sessionAction = null }
        return
    }
    CompositionLocalProvider(LocalManagementDialogs provides true) {
        WorkspaceDialog(onDismissRequest = close,
        title = { if (sources) Text(stringResource(R.string.preview_sources)) else tabs.Header() },
        text = { Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            if (sources) {
                SourceSettings(queries, expanded, ::expand, confirming) { confirming = it }
            } else if (tabs.selected != tabs.role) {
                tabs.Empty()
            } else {
                tabs.Summary()
                actions()
                PreviewToolButton(R.string.preview_sources) { sources = true }
                PreviewSessionActions(activity, queries.owner, queries.wallpaperOrigin()) { sessionAction = it }
            }
        } }, confirmButton = { TextButton(onClick = close) { Text(stringResource(if (sources) R.string.ui_back else R.string.ui_done)) } })
    }
}

@Composable
internal fun PreviewToolButton(label: Int, enabled: Boolean = true, click: () -> Unit) {
    OutlinedButton(onClick = click, enabled = enabled, modifier = Modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.medium) { Text(stringResource(label)) }
}

@Composable
private fun SourceSettings(queries: PreviewQuerySession, expanded: Int?, expand: (Int?) -> Unit,
                           confirming: Boolean, confirm: (Boolean) -> Unit) {
    fun toggle(title: Int) = expand(if (expanded == title) null else title)
    val agent = queries.previewAgent
    val modelTitle = R.string.preview_agent_model
    SourceSection(modelTitle, agent.modelName ?: stringResource(R.string.preview_agent_off),
        expanded == modelTitle, { toggle(modelTitle) }) {
        val profiles by produceState<List<ModelStore.Profile>?>(null, agent) {
            value = withContext(Dispatchers.IO) { agent.profiles() }
        }
        var pendingId by rememberSaveable { mutableStateOf<String?>(null) }
        ChoiceRow(stringResource(R.string.preview_agent_off), agent.modelId == null) {
            agent.select(null)
            expand(null)
        }
        if (profiles == null) LinearProgressIndicator(Modifier.fillMaxWidth())
        for (profile in profiles.orEmpty()) {
            ChoiceRow(profile.name, agent.modelId == profile.id) {
                if (agent.modelId == profile.id) expand(null) else {
                    pendingId = profile.id
                    confirm(true)
                }
            }
            if (confirming && pendingId == profile.id) InlineConfirmation(agent.disclosure(profile), { confirm(false) }) {
                agent.select(profile)
                expand(null)
            }
        }
    }
    for (source in queries.sources) key(source.title) {
        SourceSection(source.title, stringResource(source.currentLabel), expanded == source.title, { toggle(source.title) }) {
            fun apply(mode: FixtureMode) {
                queries.selectSource(source, mode)
                expand(null)
            }
            for ((mode, label) in source.modes) {
                ChoiceRow(stringResource(label), mode == source.mode) {
                    if (mode == FixtureMode.DEVICE && mode != source.mode) confirm(true) else apply(mode)
                }
                if (mode == FixtureMode.DEVICE && confirming) InlineConfirmation(
                    stringResource(R.string.runner_preview_disclosure), { confirm(false) }) { apply(mode) }
            }
        }
    }
}

@Composable
private fun SourceSection(title: Int, current: String, expanded: Boolean, toggle: () -> Unit, options: @Composable () -> Unit) {
    val state = stringResource(if (expanded) R.string.preview_expanded else R.string.preview_collapsed)
    OutlinedCard(modifier = Modifier.fillMaxWidth(), shape = MaterialTheme.shapes.medium) {
        Row(Modifier.fillMaxWidth().clickable(role = Role.Button, onClick = toggle)
            .semantics { stateDescription = state }.padding(horizontal = 16.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(stringResource(title), style = MaterialTheme.typography.labelLarge)
                Text(current, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            Icon(painterResource(R.drawable.studio_chev), null, Modifier.size(20.dp).rotate(if (expanded) -90f else 90f))
        }
        if (expanded) {
            HorizontalDivider()
            Column(Modifier.fillMaxWidth().selectableGroup()) { options() }
        }
    }
}

@Composable
private fun ChoiceRow(label: String, selected: Boolean, click: () -> Unit) {
    Row(Modifier.fillMaxWidth().selectable(selected, role = Role.RadioButton, onClick = click)
        .heightIn(min = 48.dp).padding(horizontal = 16.dp), verticalAlignment = Alignment.CenterVertically) {
        RadioButton(selected, onClick = null, modifier = Modifier.padding(end = 12.dp))
        Text(label, style = MaterialTheme.typography.bodyMedium)
    }
}

@Composable
private fun InlineConfirmation(message: String, cancel: () -> Unit, accept: () -> Unit) {
    Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp)) {
        Text(message, style = MaterialTheme.typography.bodyMedium)
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
            TextButton(onClick = cancel) { Text(stringResource(android.R.string.cancel)) }
            TextButton(onClick = accept) { Text(stringResource(android.R.string.ok)) }
        }
    }
}
