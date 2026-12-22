package dev.atelier.launcher

import android.app.Activity
import android.content.Intent
import android.provider.Settings
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.LifecycleEventObserver
import kotlinx.coroutines.*

internal class DesktopSetup(private val activity: Activity) {
    private data class Prompt(val paper: PaperPolicy.Live?, val name: String, val next: () -> Unit)
    private var prompt by mutableStateOf<Prompt?>(null)
    private var returning by mutableStateOf(false)
    private var preparing = false

    fun beforeLeaving(version: DesktopDeployment.Version? = null, digest: String? = null,
                      onlyPaper: Boolean = false, proceed: () -> Unit) {
        if (preparing || prompt != null) return
        preparing = true
        (activity as ComponentActivity).lifecycleScope.launch {
            val live = try {
                withContext(Dispatchers.IO) {
                    ProfileStore(activity).use { store ->
                        val v = version ?: DesktopDeployment.active(store.readableDatabase)
                        PaperPolicy.prepare(store, v, digest)?.takeUnless { it.installed(activity) }
                    }
                }
            } catch (cancel: CancellationException) { throw cancel }
            catch (e: Exception) {
                Toast.makeText(activity, e.localizedMessage, Toast.LENGTH_LONG).show()
                null
            } finally { preparing = false }
            fun home() {
                if (onlyPaper || HomeRole.held(activity)) proceed()
                else prompt = Prompt(null, "", proceed)
            }
            if (live != null) prompt = Prompt(live, CommonProfiles.projectName(activity, live.project), ::home)
            else home()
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
        val folio = builtin ?: ProfileStore(activity).use {
            PaperPolicy.effective(it, DesktopDeployment.active(it.readableDatabase))?.builtin == true
        }
        if (!WallpaperDeployment.open(activity, folio)) activity.startActivity(Intent(Intent.ACTION_SET_WALLPAPER))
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
        DisposableEffect(lifecycle, pending) {
            val observer = LifecycleEventObserver { _, event ->
                if (event == Lifecycle.Event.ON_RESUME && returning) {
                    returning = false
                    if (pending.paper?.installed(activity) ?: HomeRole.held(activity)) advance()
                }
            }
            lifecycle.addObserver(observer)
            onDispose { lifecycle.removeObserver(observer) }
        }
        val label = if (pending.paper != null) R.string.desktop_setup_wallpaper else R.string.ui_choose_default_launcher
        WorkspaceDialog(onDismissRequest = ::advance, title = { Text(stringResource(label)) },
            text = { Text(if (pending.paper != null) "请在系统预览中将「" + pending.name + "」设置为主屏动态壁纸。"
                else "将本应用设为默认桌面，按主页键即可返回所选项目。") },
            confirmButton = { Button(onClick = {
                val paper = pending.paper
                if (paper != null) chooseWallpaper(paper.builtin) else chooseHome()
            }) { Text(stringResource(label)) } },
            dismissButton = { TextButton(onClick = ::advance) { Text("稍后") } })
    }
}
