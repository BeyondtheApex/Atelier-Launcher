package dev.flutterlauncher.home

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import dev.flutterlauncher.contract.RunnerPeer

internal fun runnerStatusResource(error: Throwable): Int? = when (error) {
    is PackageManager.NameNotFoundException -> R.string.runner_absent
    is SecurityException -> R.string.runner_identity_mismatch
    is HostError -> when (error.code) {
        "runner_absent" -> R.string.runner_absent
        "identity_mismatch" -> R.string.runner_identity_mismatch
        "runner_bind_rejected" -> R.string.runner_bind_rejected
        "runner_unavailable" -> R.string.runner_unavailable
        else -> null
    }
    else -> null
}

internal fun checkPreviewRunner(activity: Activity): Int? = try {
    RunnerPeer.uid(activity, RunnerPeer.RUNNER)
    null
} catch (error: PackageManager.NameNotFoundException) {
    R.string.runner_absent
} catch (error: SecurityException) {
    R.string.runner_identity_mismatch
}

internal fun Activity.showRunnerPreviewGate(status: Int) {
    val shell = WorkspaceWindow(this) { RunnerPreviewGate(status, ::finishAndRemoveTask) }
    shell.subtitle(R.string.ui_preview_runner_requirement)
    shell.action(R.drawable.studio_activity, R.string.resource_title, false) {
        startActivity(Intent(this, ResourcesActivity::class.java))
    }
    ManagerWindow.installShell(this, shell)
}

@Composable
private fun RunnerPreviewGate(status: Int, endPreview: () -> Unit) {
    Column(
        Modifier.padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        PreviewRunnerStatus(status)
        OutlinedButton(onClick = endPreview, modifier = Modifier.fillMaxWidth()) {
            Text(stringResource(R.string.ui_end_preview))
        }
    }
}

@Composable
internal fun PreviewRunnerStatus(status: Int) {
    WorkspaceSection(R.string.runner_status) {
        if (status == R.string.runner_bind_rejected || status == R.string.runner_unavailable) {
            RunnerConnectionHelp(status)
        } else {
            Text(stringResource(status), modifier = Modifier.padding(12.dp))
        }
    }
}

@Composable
internal fun RunnerConnectionHelp(status: Int? = null) {
    val context = LocalContext.current
    val vivo = Build.MANUFACTURER.equals("vivo", ignoreCase = true) ||
        Build.BRAND.equals("iQOO", ignoreCase = true)
    var settingsUnavailable by remember { mutableStateOf(false) }
    Column(Modifier.fillMaxWidth().padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        status?.let {
            Text(stringResource(if (it == R.string.runner_bind_rejected && !vivo) R.string.runner_start_rejected else it))
        }
        Text(stringResource(if (vivo) R.string.runner_associated_startup_help else R.string.runner_startup_help))
        Text(stringResource(if (vivo) R.string.launcher_link_background_vivo else R.string.launcher_link_background_help))
        fun open(intent: Intent): Boolean = try {
            context.startActivity(intent)
            true
        } catch (_: ActivityNotFoundException) {
            false
        } catch (_: SecurityException) {
            false
        }
        fun appInfo(packageName: String) =
            Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", packageName, null))
        if (vivo) OutlinedButton(onClick = {
            val startup = Intent().setClassName("com.vivo.appfilter", "com.vivo.appfilter.activity.StartupManagerActivityRom30")
            settingsUnavailable = !(open(startup) || open(appInfo(RunnerPeer.RUNNER)))
        }) {
            Text(stringResource(R.string.runner_open_startup_settings))
        }
        OutlinedButton(onClick = {
            settingsUnavailable = !open(appInfo(RunnerPeer.RUNNER))
        }) {
            Text(stringResource(R.string.runner_open_app_settings))
        }
        OutlinedButton(onClick = {
            settingsUnavailable = !open(appInfo(context.packageName))
        }) {
            Text(stringResource(R.string.launcher_link_open_home_settings))
        }
        if (settingsUnavailable) Text(stringResource(R.string.runner_startup_settings_unavailable))
    }
}
