package dev.flutterlauncher.home

import android.content.Intent
import android.content.ActivityNotFoundException
import android.os.ParcelFileDescriptor
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import dev.flutterlauncher.contract.PreviewBackground
import dev.flutterlauncher.contract.HiddenLayer
import android.os.Bundle
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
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
        if (!visible) {
            val active = PreviewLayers.hiddenLayer(members.getBundle(role))
            val choices = listOf(
                Triple(HiddenLayer.KEEP_RUNNING, R.string.layer_mode_linked, R.string.layer_keep_running),
                Triple(HiddenLayer.BACKGROUND, R.string.layer_mode_background, R.string.layer_background),
                Triple(HiddenLayer.DISCONNECT, R.string.layer_mode_disconnected, R.string.layer_disconnect)
            )
            Options(R.string.layer_when_hidden, active, choices) { option ->
                members = PreviewLayers.command(activity, "hiddenBehavior", Bundle(info).apply {
                    putString(PreviewLayers.WHEN_HIDDEN, option.name)
                })
            }
            Text(stringResource(choices.first { it.first == active }.third),
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        HorizontalDivider()
    }

    @Composable private fun <T> Options(
        title: Int, active: T, choices: List<Triple<T, Int, Int>>, choose: (T) -> Unit
    ) {
        val groupLabel = stringResource(title)
        Surface(shape = MaterialTheme.shapes.medium, color = MaterialTheme.colorScheme.surfaceVariant) {
            Row(Modifier.fillMaxWidth().selectableGroup().semantics { contentDescription = groupLabel }
                .padding(3.dp)) {
                for ((option, label, description) in choices) {
                    val selected = active == option
                    val detail = stringResource(description)
                    Surface(
                        modifier = Modifier.weight(1f),
                        shape = MaterialTheme.shapes.small,
                        color = if (selected) MaterialTheme.colorScheme.primary else androidx.compose.ui.graphics.Color.Transparent,
                        contentColor = if (selected) MaterialTheme.colorScheme.onPrimary else MaterialTheme.colorScheme.onSurfaceVariant
                    ) {
                        Box(
                            Modifier.fillMaxWidth().heightIn(min = 48.dp)
                                .selectable(selected, enabled = !busy, role = Role.RadioButton) {
                                    choose(option)
                                }.semantics { stateDescription = detail },
                            contentAlignment = Alignment.Center
                        ) {
                            Text(stringResource(label), style = MaterialTheme.typography.labelLarge,
                                textAlign = androidx.compose.ui.text.style.TextAlign.Center)
                        }
                    }
                }
            }
        }
    }

    private fun background(choice: PreviewBackground, photo: ParcelFileDescriptor? = null) =
        PreviewLayers.command(activity, "background", Bundle(info).apply {
            putString(PreviewBackground.KEY, choice.name)
            if (photo != null) putParcelable(PreviewBackground.IMAGE, photo)
        })

    @Composable private fun Background(home: Bundle) {
        val active = PreviewBackground.read(home.getString(PreviewBackground.KEY))
        val choices = listOf(
            PreviewBackground.DEFAULT to R.string.layer_bg_default,
            PreviewBackground.SYSTEM to R.string.layer_bg_system,
            PreviewBackground.GRADIENT to R.string.layer_bg_gradient,
            PreviewBackground.PHOTO to R.string.layer_bg_photo
        )
        val scope = rememberCoroutineScope()
        val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            if (uri != null) scope.launch {
                busy = true
                try {
                    members = withContext(Dispatchers.IO) {
                        previewPhoto(activity, uri).use {
                            ensureActive()
                            background(PreviewBackground.PHOTO, it)
                        }
                    }
                } catch (cancel: CancellationException) {
                    throw cancel
                } catch (_: Exception) {
                    message = activity.getString(R.string.layer_bg_failed)
                } finally {
                    busy = false
                }
            }
        }
        Text(stringResource(R.string.layer_bg), style = MaterialTheme.typography.labelLarge)
        Options(R.string.layer_bg, active, choices.map { Triple(it.first, it.second, it.second) }) { choice ->
            message = ""
            if (choice != PreviewBackground.PHOTO) members = background(choice)
            else try {
                picker.launch(arrayOf("image/*"))
            } catch (_: ActivityNotFoundException) {
                message = activity.getString(R.string.ui_no_image_picker_available)
            }
        }
        if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
        Text(stringResource(R.string.layer_bg_hint), style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant)
        HorizontalDivider()
    }

    private data class Choice(val id: String, val label: String, val build: String?)
    @Composable fun Empty() {
        if (message.isNotBlank()) Text(message, color = MaterialTheme.colorScheme.error)
        if (!adding) {
            if (role == OutputTargets.HOME && selected == OutputTargets.PAPER &&
                members.getBundle(OutputTargets.PAPER) == null) {
                members.getBundle(role)?.let { Background(it) }
            }
            PreviewToolButton(R.string.layer_add, enabled = !busy) { adding = true }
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
