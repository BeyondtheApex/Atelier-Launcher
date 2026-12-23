package dev.atelier.launcher

import android.app.Activity
import android.content.Intent
import android.provider.Settings
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.LifecycleEventObserver
import kotlinx.coroutines.*

internal class DesktopSetup(private val activity: Activity) {
    internal data class Steps(val wallpaper: Boolean, val home: Boolean) {
        val complete get() = !wallpaper && !home
        val combined get() = wallpaper && home

        // A cancelled system picker leaves the same actions available.
        fun remaining(wallpaperSet: Boolean, homeHeld: Boolean) =
            Steps(wallpaper && !wallpaperSet, home && !homeHeld)
    }

    private data class Paper(val live: PaperPolicy.Live, val support: PaperPolicy.Support, val name: String)
    private class Prompt(val paper: Paper?, val initial: Steps, val next: () -> Unit) {
        var remaining by mutableStateOf(initial)
    }
    private var prompt by mutableStateOf<Prompt?>(null)
    private var returning by mutableStateOf(false)
    private var preparing = false

    fun beforeLeaving(version: DesktopDeployment.Version? = null, digest: String? = null,
                      onlyPaper: Boolean = false, proceed: () -> Unit) {
        if (preparing || prompt != null) return
        preparing = true
        (activity as ComponentActivity).lifecycleScope.launch {
            val prepared = try {
                withContext(Dispatchers.IO) {
                    ProfileStore(activity).use { store ->
                        val v = version ?: DesktopDeployment.active(store.readableDatabase)
                        PaperPolicy.prepare(store, v, digest)?.let { it to it.support(activity) }
                    }
                }
            } catch (cancel: CancellationException) { throw cancel }
            catch (e: Exception) {
                Toast.makeText(activity, e.localizedMessage, Toast.LENGTH_LONG).show()
                null
            } finally { preparing = false }
            fun offer(paper: Paper? = null) {
                val steps = Steps(paper != null, !onlyPaper && !HomeRole.held(activity))
                if (steps.complete) proceed() else prompt = Prompt(paper, steps, proceed)
            }
            val (live, support) = prepared ?: return@launch offer()
            val placement = live.placement(activity)
            if (support.installed(placement) || support.mismatch(placement) != null) {
                PaperPolicy.warnIfNeeded(activity, live, support, placement) { offer() }
            } else {
                offer(Paper(live, support, CommonProfiles.projectName(activity, live.project)))
            }
        }
    }

    private fun open(action: () -> Unit) {
        try {
            action()
            returning = prompt != null
        } catch (_: RuntimeException) {
            Toast.makeText(activity, R.string.desktop_setup_unavailable, Toast.LENGTH_LONG).show()
        }
    }

    fun chooseHome() = open {
        try { HomeRole.choose(activity, 81) }
        catch (_: RuntimeException) { activity.startActivity(Intent(Settings.ACTION_HOME_SETTINGS)) }
    }

    fun chooseWallpaper(builtin: Boolean? = null) = open {
        val owner = activity as ComponentActivity
        val live = if (builtin != null) null else ProfileStore(owner).use {
            PaperPolicy.effective(it, DesktopDeployment.active(it.readableDatabase))
        }
        val opened = if (live == null) WallpaperDeployment.open(owner, builtin ?: false)
            else WallpaperDeployment.open(owner, live.builtin) { PaperPolicy.checkAfterPicker(owner, live) }
        if (!opened) owner.startActivity(Intent(Intent.ACTION_SET_WALLPAPER))
    }

    @Composable fun Dialog() {
        val pending = prompt ?: return
        val lifecycle = LocalLifecycleOwner.current.lifecycle
        fun advance() {
            if (pending !== prompt) return
            returning = false
            prompt = null
            pending.next()
        }
        val paper = pending.paper
        DisposableEffect(lifecycle, pending) {
            val observer = LifecycleEventObserver { _, event ->
                if (event == Lifecycle.Event.ON_RESUME && returning && pending === prompt) {
                    returning = false
                    val placement = paper?.live?.placement(activity)
                    fun update(wallpaperSet: Boolean) {
                        if (pending !== prompt) return
                        pending.remaining = pending.initial.remaining(wallpaperSet,
                            pending.initial.home && HomeRole.held(activity))
                        if (pending.remaining.complete) advance()
                    }
                    if (paper != null && placement != null && paper.support.mismatch(placement) != null) {
                        PaperPolicy.warnIfNeeded(activity as ComponentActivity, paper.live, paper.support, placement) {
                            update(true)
                        }
                    } else {
                        update(paper != null && placement != null && paper.support.installed(placement))
                    }
                }
            }
            lifecycle.addObserver(observer)
            onDispose { lifecycle.removeObserver(observer) }
        }
        val homeHint = stringResource(R.string.desktop_setup_home_hint)
        val paperHint = paper?.let {
            stringResource(if (it.support.home) R.string.paper_choose_home else R.string.paper_choose_lock, it.name)
        }
        if (pending.initial.combined) {
            // Keep both rows mounted while returning from either system picker.
            WorkspaceDialog(onDismissRequest = ::advance,
                title = { Text(stringResource(R.string.desktop_setup_title)) },
                text = {
                    Column(Modifier.verticalScroll(rememberScrollState())) {
                        SetupRow(R.string.desktop_setup_paper_label, requireNotNull(paperHint), pending.remaining.wallpaper) {
                            chooseWallpaper(requireNotNull(paper).live.builtin)
                        }
                        HorizontalDivider()
                        SetupRow(R.string.desktop_setup_home_label, homeHint, pending.remaining.home, ::chooseHome)
                    }
                },
                confirmButton = { TextButton(onClick = ::advance) { Text(stringResource(R.string.ui_later)) } })
            return
        }
        val label = if (paper != null) R.string.desktop_setup_wallpaper else R.string.ui_choose_default_launcher
        WorkspaceDialog(onDismissRequest = ::advance, title = { Text(stringResource(label)) },
            text = { Text(paperHint ?: homeHint) },
            confirmButton = { Button(onClick = {
                if (paper != null) chooseWallpaper(paper.live.builtin) else chooseHome()
            }) { Text(stringResource(label)) } },
            dismissButton = { TextButton(onClick = ::advance) { Text(stringResource(R.string.ui_later)) } })
    }
}

@Composable
private fun SetupRow(label: Int, hint: String, needed: Boolean, choose: () -> Unit) {
    Row(Modifier.fillMaxWidth().padding(vertical = 10.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(stringResource(label), style = MaterialTheme.typography.titleSmall)
            Text(hint, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        FilledTonalButton(enabled = needed, onClick = choose) {
            Text(stringResource(if (needed) R.string.desktop_setup_choose else R.string.desktop_setup_done))
        }
    }
}
