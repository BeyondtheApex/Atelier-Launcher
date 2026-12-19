package dev.flutterlauncher.home

import android.app.Activity
import android.content.Intent
import android.os.Build
import android.content.pm.PackageManager
import android.os.PowerManager
import android.net.Uri
import android.provider.Settings
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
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
        Modifier.verticalScroll(rememberScrollState()).padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        PreviewRunnerStatus(status)
        OutlinedButton(onClick = endPreview, modifier = Modifier.fillMaxWidth()) {
            Text(stringResource(R.string.ui_end_preview))
        }
    }
}

@Composable
internal fun PreviewRunnerStatus(status: Int) = RunnerSettings(status, probe = false)

@Composable
internal fun RunnerPage(
    status: Int?,
    probe: Boolean = true,
    showStatus: Boolean = true,
    content: @Composable () -> Unit
) {
    Box(Modifier.fillMaxSize()) {
        content()
        if (showStatus) Box(Modifier.align(Alignment.BottomEnd).padding(end = 12.dp, bottom = 12.dp)) {
            RunnerSettings(status, probe, pinned = true)
        }
    }
}

@Composable
private fun RunnerSettings(status: Int?, probe: Boolean, pinned: Boolean = false) {
    val context = LocalContext.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    var issue by remember(status) { mutableStateOf(status) }
    var connected by remember(status) { mutableStateOf(false) }
    var exempt by remember { mutableStateOf(false) }
    LaunchedEffect(lifecycle, status, probe) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            exempt = context.getSystemService(PowerManager::class.java).isIgnoringBatteryOptimizations(RunnerPeer.RUNNER)
            if (probe) {
                val failure = withContext(Dispatchers.IO) {
                    try {
                        withRunner(context) { _, _ -> Unit }
                        null
                    } catch (cancel: CancellationException) {
                        throw cancel
                    } catch (error: Exception) {
                        runnerStatusResource(error) ?: R.string.runner_unavailable
                    }
                }
                connected = failure == null
                issue = failure
            }
        }
    }
    var expanded by rememberSaveable { mutableStateOf(!pinned && issue != null) }
    val unavailable = issue == R.string.runner_absent || issue == R.string.runner_identity_mismatch
    val title = stringResource(R.string.runner_status)
    val state = stringResource(when {
        issue == R.string.runner_absent -> R.string.runner_missing
        issue != null -> R.string.runner_failed
        connected -> R.string.runner_connected
        else -> R.string.runner_checking
    })
    val colors = MaterialTheme.colorScheme
    val tint = if (issue != null) colors.error else colors.primary
    val details: @Composable () -> Unit = {
        Text(stringResource(when {
            unavailable -> requireNotNull(issue)
            connected -> R.string.runner_connected_help
            else -> R.string.runner_startup_help
        }), style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
        RunnerControls(unavailable, exempt, connected)
    }
    if (pinned) {
        val circle = androidx.compose.foundation.shape.CircleShape
        Surface(onClick = { expanded = true }, shape = circle, color = colors.surfaceContainerHigh, shadowElevation = 4.dp) {
            Box(Modifier.size(48.dp), contentAlignment = Alignment.Center) {
                Icon(androidx.compose.ui.res.painterResource(R.drawable.studio_activity), "$title · $state",
                    Modifier.size(24.dp), tint = tint)
                Box(Modifier.align(Alignment.TopEnd).padding(5.dp).size(12.dp).background(when {
                    issue != null -> colors.error
                    connected -> androidx.compose.ui.res.colorResource(R.color.management_used)
                    else -> colors.outline
                }, circle).border(2.dp, colors.surfaceContainerHigh, circle))
            }
        }
        if (expanded) WorkspaceDialog(onDismissRequest = { expanded = false },
            title = { Text("$title · $state", color = tint) }, confirmButton = { TextButton({ expanded = false }) { Text(stringResource(R.string.ui_close)) } },
            text = { Column(Modifier.verticalScroll(rememberScrollState())) { details() } })
        return
    }
    Surface(shape = MaterialTheme.shapes.medium, border = BorderStroke(1.dp, colors.outlineVariant)) {
        Column(Modifier.fillMaxWidth().padding(horizontal = 12.dp)) {
            Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).toggleable(expanded) { expanded = it },
                verticalAlignment = Alignment.CenterVertically) {
                Text(title, Modifier.weight(1f), style = MaterialTheme.typography.titleSmall)
                Text(state, style = MaterialTheme.typography.labelMedium, color = tint)
                Icon(androidx.compose.ui.res.painterResource(R.drawable.studio_chev), null,
                    Modifier.padding(start = 8.dp).size(18.dp).rotate(if (expanded) 90f else 0f))
            }
            if (expanded) {
                details()
                Spacer(Modifier.height(6.dp))
            }
        }
    }
}

@Composable
private fun RunnerControls(unavailable: Boolean, exempt: Boolean, connected: Boolean) {
    val context = LocalContext.current
    val uri = Uri.fromParts("package", RunnerPeer.RUNNER, null)
    fun open(intent: Intent): Boolean = try {
        context.startActivity(intent)
        true
    } catch (_: android.content.ActivityNotFoundException) {
        false
    } catch (_: SecurityException) {
        false
    }
    fun unavailableMessage() {
        android.widget.Toast.makeText(context, R.string.runner_startup_settings_unavailable, android.widget.Toast.LENGTH_LONG).show()
    }

    val startup = remember(context) { startupPage(context) }
    var failed by remember(startup) { mutableStateOf(false) }
    val launch: (() -> Unit)? = if (startup == null || failed) null else ({
        if (!open(startup.intent)) {
            failed = true
            unavailableMessage()
        }
    })

    @Composable fun permission(label: Int, state: Int, action: (() -> Unit)? = null) {
        Row(Modifier.fillMaxWidth().heightIn(min = 44.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(stringResource(label), Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
            if (unavailable) Text("—")
            else if (action == null) Text(stringResource(state), style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
            else TextButton(onClick = action, contentPadding = PaddingValues(horizontal = 4.dp)) {
                Text(stringResource(state))
                Glyph(R.drawable.studio_chev)
            }
        }
    }
    when {
        connected -> permission(R.string.runner_start, R.string.runner_reachable)
        launch != null && startup?.linked == true -> permission(R.string.runner_start, R.string.runner_check, launch)
        else -> permission(R.string.runner_start, R.string.runner_no_link)
    }
    if (exempt) permission(R.string.runner_battery, R.string.runner_exempt)
    else permission(R.string.runner_battery, R.string.runner_request) {
        val allowed = context.packageManager.checkPermission(android.Manifest.permission.REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
            RunnerPeer.RUNNER) == PackageManager.PERMISSION_GRANTED
        if (allowed && open(Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, uri))) return@permission
        if (!open(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))) unavailableMessage()
    }
    if (launch != null) permission(R.string.runner_auto, R.string.runner_optional, launch)
    else permission(R.string.runner_auto, if (connected) R.string.runner_skip else R.string.runner_no_link)

}

private data class StartupPage(val intent: Intent, val linked: Boolean)

// These OEM pages are optional. An application details screen has no standard launch controls.
private fun startupPage(context: android.content.Context): StartupPage? {
    val pages = when (Build.MANUFACTURER.lowercase()) {
        "vivo", "iqoo" -> listOf("com.vivo.appfilter" to "com.vivo.appfilter.activity.StartupManagerActivityRom30")
        "huawei", "honor" -> listOf(
            "com.huawei.systemmanager" to "com.huawei.systemmanager.startupmgr.ui.StartupNormalAppListActivity",
            "com.hihonor.systemmanager" to "com.hihonor.systemmanager.startupmgr.ui.StartupNormalAppListActivity"
        )
        "xiaomi", "redmi", "poco" -> listOf("com.miui.securitycenter" to "com.miui.permcenter.autostart.AutoStartManagementActivity")
        "oppo", "oneplus", "realme" -> listOf(
            "com.coloros.safecenter" to "com.coloros.safecenter.permission.startup.StartupAppListActivity",
            "com.oplus.safecenter" to "com.oplus.safecenter.startupapp.StartupAppListActivity"
        )
        else -> return null
    }
    for ((pkg, name) in pages) {
        val intent = Intent().setClassName(pkg, name).putExtra("packageName", RunnerPeer.RUNNER)
        val info = context.packageManager.resolveActivity(intent, 0)?.activityInfo ?: continue
        if (!info.exported || !info.enabled || !info.applicationInfo.enabled) continue
        if (info.permission?.let { context.checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED } == true) continue
        return StartupPage(intent, linked = pkg == "com.huawei.systemmanager" || pkg == "com.hihonor.systemmanager")
    }
    return null
}
