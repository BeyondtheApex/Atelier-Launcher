package dev.flutterlauncher.home

import android.content.Intent
import android.os.Bundle
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.selectable
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.*
import androidx.compose.ui.unit.dp
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.*

internal fun String.layerTitle() = if (this == OutputTargets.HOME) R.string.tab_desktop else R.string.tab_wallpaper

internal class LayerTabs(private val activity: PreviewToolsHost, queries: PreviewQuerySession) {
    val info = PreviewLayers.info(queries.owner, queries.session)
    val role = info.getString(PreviewLayers.ROLE)!!
    private val group = info.getString(PreviewLayers.GROUP)!!
    private var members by mutableStateOf(PreviewLayers.command(activity, "get", info))
    var selected by mutableStateOf(role)
    var adding by mutableStateOf(false)
    private var message by mutableStateOf("")
    private var busy by mutableStateOf(false)
    private val project = info.getString("project")!!
    private val name = runCatching { ShellProjects(activity).get(project).name() }.getOrDefault(project)
    private val mode = if (info.getString("slot")!!.startsWith("jit")) "JIT" else "AOT"

    fun select(tab: String) {
        selected = tab
        adding = false
        message = ""
        members = PreviewLayers.command(activity, "tab", Bundle(info).apply { putString(PreviewLayers.ROLE, tab) })
        val other = members.getBundle(tab) ?: return
        if (tab == role) return
        val type = when (other.getString("slot")) {
            "jit" -> RunnerToolsActivity::class.java
            "jit2" -> SecondRunnerToolsActivity::class.java
            "aot" -> AotToolsActivity::class.java
            "aot2" -> SecondAotToolsActivity::class.java
            else -> return
        }
        activity.startActivity(Intent(activity, type).putExtra("project", other.getString("project"))
            .putExtra("session", other.getString("session")).putExtra("tabSwitch", true)
            .addFlags(Intent.FLAG_ACTIVITY_NO_ANIMATION))
        activity.finish()
    }

    @Composable fun Header() {
        LaunchedEffect(Unit) {
            if (!activity.intent.getBooleanExtra("tabSwitch", false)) {
                members.getBundle(role)?.getString("tab")?.takeIf { it != role }?.let(::select)
            }
        }
        @OptIn(ExperimentalLayoutApi::class)
        FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            Box(Modifier.heightIn(min = 48.dp), contentAlignment = Alignment.CenterStart) { Text(stringResource(R.string.studio_tools)) }
            Row {
                for (tab in listOf(OutputTargets.HOME, OutputTargets.PAPER)) {
                    val entry = members.getBundle(tab)
                    val show = entry?.getBoolean(PreviewLayers.SHOW) == true
                    val description = stringResource(when {
                        entry == null -> R.string.layer_empty
                        show -> R.string.layer_running
                        else -> R.string.layer_hidden
                    })
                    val active = selected == tab
                    Surface(color = if (active) MaterialTheme.colorScheme.secondaryContainer else MaterialTheme.colorScheme.surface,
                        shape = MaterialTheme.shapes.medium, modifier = Modifier.selectable(active, role = Role.Tab) { select(tab) }
                            .semantics { stateDescription = description }) {
                        Row(Modifier.heightIn(min = 48.dp).padding(horizontal = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                            Text(when { entry == null -> "○ "; show -> "● "; else -> "◐ " },
                                color = if (show) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outline)
                            Text(stringResource(tab.layerTitle()), style = MaterialTheme.typography.labelLarge)
                        }
                    }
                }
            }
        }
    }

    @Composable fun Summary() {
        val visible = members.getBundle(role)?.getBoolean(PreviewLayers.SHOW) ?: true
        val canHide = members.keySet().any { it != role && members.getBundle(it)?.getBoolean(PreviewLayers.SHOW) == true }
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(name, style = MaterialTheme.typography.bodyMedium)
                Text(mode + " · " + stringResource(if (visible) R.string.layer_running else R.string.layer_hidden),
                    color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
            }
            Text(stringResource(R.string.layer_show), style = MaterialTheme.typography.labelLarge)
            Spacer(Modifier.width(8.dp))
            Switch(visible, { show ->
                members = PreviewLayers.command(activity, "toggle", Bundle(info).apply { putBoolean(PreviewLayers.SHOW, show) })
            }, enabled = !visible || canHide)
        }
        HorizontalDivider()
    }

    private data class Choice(val id: String, val label: String, val build: String?)
    @Composable fun Empty() {
        if (message.isNotBlank()) Text(message, color = MaterialTheme.colorScheme.error)
        if (!adding) {
            PreviewToolButton(R.string.layer_add) { adding = true }
            return
        }
        val target = selected
        val options by produceState<List<Choice>?>(null, target) {
            value = withContext(Dispatchers.IO) {
                buildList {
                    val builds = ProjectCompiler(activity)
                    ShellProjects(activity).list().sortedBy { it.id() != project }.forEach { item ->
                        if (runCatching { PreviewLayers.targets(activity, item.id(), null).has(target) }.getOrDefault(false))
                            add(Choice(item.id(), item.name() + " · JIT", null))
                        builds.compatibleBuilds(item).use { stream ->
                            stream.forEach { b ->
                                if (OutputTargets.build(b.receipt.parent).has(target))
                                    add(Choice(item.id(), item.name() + " · AOT · " + b.id().take(8), b.id()))
                            }
                        }
                    }
                }
            }
        }
        if (options == null || busy) LinearProgressIndicator(Modifier.fillMaxWidth())
        if (options?.isEmpty() == true) Text(stringResource(R.string.no_target_build))
        options.orEmpty().forEach { choice ->
            OutlinedButton(modifier = Modifier.fillMaxWidth(), enabled = !busy, onClick = {
                CapabilityReviewDialog.before(activity, choice.id, choice.build, {
                    busy = true
                    activity.lifecycleScope.launch {
                        try {
                            withContext(Dispatchers.IO) {
                                PreviewTask.replace(activity, choice.id, choice.build, null, null, output = target, previewId = group)
                            }
                            activity.finish()
                        } catch (e: Exception) { message = e.localizedMessage.orEmpty() }
                        finally { busy = false }
                    }
                })
            }) { Text(choice.label) }
        }
    }
}
