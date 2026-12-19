package dev.flutterlauncher.home

import android.app.Activity
import android.app.WallpaperManager
import android.content.Context
import android.content.Intent
import android.provider.Settings
import android.widget.Toast
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle

internal class DesktopSetup(private val activity: Activity) {
    private val preferences = activity.getSharedPreferences("desktop-setup", Context.MODE_PRIVATE)
    private data class Status(val home: Boolean, val wallpaper: Boolean)
    private data class Prompt(val builtin: Boolean, val proceed: () -> Unit)
    private var prompt by mutableStateOf<Prompt?>(null)
    private var returning by mutableStateOf(false)

    private fun status() = Status(
        runCatching { HomeRole.held(activity) }.getOrDefault(false),
        runCatching {
            WallpaperManager.getInstance(activity).wallpaperInfo?.packageName == activity.packageName
        }.getOrDefault(false)
    )

    fun beforeLeaving(builtin: Boolean = false, proceed: () -> Unit) {
        if (preferences.getBoolean("skip", false) || status().let { it.home && it.wallpaper }) proceed()
        else prompt = Prompt(builtin, proceed)
    }

    private fun toast(message: Int) = Toast.makeText(activity, message, Toast.LENGTH_LONG).show()

    private fun open(action: () -> Unit) {
        try {
            action()
            returning = true
        } catch (_: RuntimeException) {
            toast(R.string.desktop_setup_unavailable)
        }
    }

    fun chooseHome() = open {
        try { HomeRole.choose(activity, 81) }
        catch (_: RuntimeException) { activity.startActivity(Intent(Settings.ACTION_HOME_SETTINGS)) }
    }

    fun chooseWallpaper(builtin: Boolean = false) = open {
        if (!WallpaperDeployment.open(activity, builtin)) activity.startActivity(Intent(Intent.ACTION_SET_WALLPAPER))
    }

    @Composable
    fun Dialog() {
        val lifecycle = LocalLifecycleOwner.current.lifecycle
        val pending = prompt
        var state by remember(pending) { mutableStateOf<Status?>(null) }
        LaunchedEffect(lifecycle, pending) {
            lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
                if (pending != null) state = status()
                if (returning) {
                    returning = false
                    toast(R.string.desktop_setup_later)
                }
            }
        }
        if (pending == null) return
        val current = state ?: return
        var skip by rememberSaveable { mutableStateOf(false) }
        WorkspaceDialog(onDismissRequest = { prompt = null },
            title = { Text(stringResource(R.string.desktop_setup_title)) },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(stringResource(R.string.desktop_setup_note), style = MaterialTheme.typography.bodyMedium)
                    @Composable fun setting(label: Int, done: Boolean, icon: Int, launch: () -> Unit) {
                        OutlinedButton(onClick = launch, modifier = Modifier.fillMaxWidth(), enabled = !done) {
                            Glyph(icon)
                            Text(stringResource(label), Modifier.weight(1f).padding(horizontal = 8.dp))
                            if (done) Text(stringResource(R.string.desktop_setup_done)) else Glyph(R.drawable.studio_chev)
                        }
                    }
                    setting(R.string.ui_choose_default_launcher, current.home, R.drawable.studio_grid, ::chooseHome)
                    setting(R.string.desktop_setup_wallpaper, current.wallpaper, R.drawable.studio_brush) {
                        chooseWallpaper(pending.builtin)
                    }
                    Text(stringResource(R.string.desktop_setup_later), style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).toggleable(skip, role = Role.Checkbox) { skip = it },
                        verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(skip, null)
                        Text(stringResource(R.string.desktop_setup_skip), Modifier.padding(start = 10.dp))
                    }
                }
            },
            dismissButton = { TextButton({ prompt = null }) { Text(stringResource(R.string.ui_cancel)) } },
            confirmButton = {
                Button({
                    prompt = null
                    if (skip) preferences.edit().putBoolean("skip", true).apply()
                    toast(R.string.desktop_setup_later)
                    pending.proceed()
                }) { Text(stringResource(R.string.desktop_setup_continue)) }
            })
    }
}
