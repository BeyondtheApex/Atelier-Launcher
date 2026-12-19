package dev.flutterlauncher.home

import android.app.Service
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.Settings
import android.os.Bundle
import android.os.PersistableBundle
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.repeatOnLifecycle
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.lifecycleScope
import androidx.core.content.ContextCompat
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class LauncherLinkService : Service() {
    override fun onBind(intent: Intent?) = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (!LauncherLink.paired(this)) {
            stopSelf(startId)
            return START_NOT_STICKY
        }
        val open = PendingIntent.getActivity(this, 0, Intent(this, LauncherLinkActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val title = getString(R.string.launcher_link_title)
        getSystemService(NotificationManager::class.java)
            .createNotificationChannel(NotificationChannel(CHANNEL, title, NotificationManager.IMPORTANCE_LOW))
        val builder = Notification.Builder(this, CHANNEL)
        startForeground(NOTIFICATION, builder.setSmallIcon(R.drawable.studio_terminal)
            .setContentTitle(title).setContentText(getString(R.string.launcher_link_listening))
            .setContentIntent(open).setOngoing(true).build())
        work.execute { LauncherLink.start(applicationContext) }
        return START_STICKY
    }

    override fun onDestroy() {
        work.execute { LauncherLink.stop() }
        super.onDestroy()
    }

    companion object {
        private const val CHANNEL = "launcher-link"
        private const val NOTIFICATION = 0x4c4c
        private val work = java.util.concurrent.ThreadPoolExecutor(1, 1, 30, java.util.concurrent.TimeUnit.SECONDS,
            java.util.concurrent.LinkedBlockingQueue()).apply { allowCoreThreadTimeOut(true) }

        internal fun keepConnected(context: Context) {
            if (!LauncherLink.paired(context)) return
            runCatching { ContextCompat.startForegroundService(context, Intent(context, LauncherLinkService::class.java)) }
                .onFailure { android.util.Log.w("LauncherLink", "Couldn't start connection service", it) }
        }
    }
}

class LauncherLinkActivity : ComponentActivity() {
    private var paired by mutableStateOf(false)
    private var shared by mutableStateOf(emptyList<String>())
    private var overlay by mutableStateOf(false)
    private var pairing by mutableStateOf("")
    private var busy by mutableStateOf(false)
    private var error by mutableStateOf(false)
    private val permission = registerForActivityResult(ActivityResultContracts.RequestPermission()) {
        if (it) pair() else error = true
    }

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        val shell = WorkspaceWindow(this) { Content() }
        shell.title(getString(R.string.launcher_link_title))
        ManagerWindow.installShell(this, shell)
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.RESUMED) {
                refreshProjects()
                ProjectCreations.remoteChanges.collect { refreshProjects() }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        paired = LauncherLink.paired(this)
        overlay = Settings.canDrawOverlays(this)
        if (paired) LauncherLinkService.keepConnected(this)
    }

    private suspend fun refreshProjects() {
        shared = withContext(Dispatchers.IO) {
            ProfileStore(applicationContext).use { store ->
                ShellProjects(applicationContext).list().filter {
                    StudioSettings.remoteGrant(store.readableDatabase, it.id()) != null
                }.map { it.name() }
            }
        }
    }

    private fun pair() {
        if (android.os.Build.VERSION.SDK_INT >= 37 &&
            checkSelfPermission("android.permission.ACCESS_LOCAL_NETWORK") != PackageManager.PERMISSION_GRANTED) {
            permission.launch("android.permission.ACCESS_LOCAL_NETWORK")
            return
        }
        change { LauncherLink.pair(applicationContext).toString() }
    }

    private fun change(operation: () -> String) {
        busy = true
        error = false
        lifecycleScope.launch {
            val result = withContext(Dispatchers.IO) { runCatching(operation) }
            pairing = result.getOrDefault("")
            paired = LauncherLink.paired(this@LauncherLinkActivity)
            if (paired) LauncherLinkService.keepConnected(this@LauncherLinkActivity)
            else stopService(Intent(this@LauncherLinkActivity, LauncherLinkService::class.java))
            error = result.isFailure
            busy = false
        }
    }

    @Composable private fun Content() {
        var status by remember { mutableStateOf("starting") }
        LaunchedEffect(paired) {
            while (paired) {
                status = if (LauncherLink.listening()) LauncherLink.runnerStatus else "offline"
                kotlinx.coroutines.delay(1500)
            }
        }
        val issue = if (paired && status != "offline") LauncherLink.runnerHint(status) else null
        RunnerPage(issue, probe = issue == null) {
            LazyColumn(Modifier.fillMaxSize().padding(16.dp), contentPadding = PaddingValues(bottom = 60.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                item {
                    Text(stringResource(when {
                        !paired -> R.string.link_unpaired
                        status == "ready" -> R.string.link_ready
                        status == "starting" -> R.string.link_starting
                        status == "offline" -> R.string.launcher_link_error
                        else -> LauncherLink.runnerHint(status) ?: R.string.link_setup
                    }), style = MaterialTheme.typography.titleMedium)
                    Text(stringResource(R.string.link_pair_help))
                    Text(stringResource(R.string.link_shared, shared.joinToString("、").ifEmpty { getString(R.string.link_none) }),
                        style = MaterialTheme.typography.bodyMedium)
                }
                item {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(::pair, enabled = !busy) { Text(stringResource(if (paired) R.string.link_replace_code else R.string.launcher_link_pair)) }
                        if (paired) OutlinedButton({
                            change { LauncherLink.revoke(applicationContext); "" }
                        }, enabled = !busy) { Text(stringResource(R.string.launcher_link_revoke)) }
                    }
                }
                if (pairing.isNotEmpty()) item {
                    OutlinedButton({
                        val clip = ClipData.newPlainText("Launcher Link", pairing)
                        clip.description.extras = PersistableBundle().apply { putBoolean("android.content.extra.IS_SENSITIVE", true) }
                        getSystemService(ClipboardManager::class.java).setPrimaryClip(clip)
                    }) { Text(stringResource(R.string.launcher_link_copy)) }
                    SelectionContainerText(pairing)
                }
                if (error) item { Text(stringResource(R.string.launcher_link_error), color = MaterialTheme.colorScheme.error) }
                item {
                    var show by androidx.compose.runtime.saveable.rememberSaveable { mutableStateOf(false) }
                    TextButton(onClick = { show = !show }) { Text(stringResource(R.string.launcher_link_background_settings)) }
                    if (show) {
                        Text(stringResource(R.string.link_launch_blocked))
                        if (!overlay) OutlinedButton(onClick = {
                            val intent = Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName"))
                            runCatching { startActivity(intent) }.onFailure {
                                startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName")))
                            }
                        }) { Text(stringResource(R.string.link_overlay_settings)) }
                    }
                }
            }
        }
    }

    @Composable private fun SelectionContainerText(value: String) {
        var visible by remember(value) { mutableStateOf(false) }
        TextButton(onClick = { visible = !visible }) { Text(stringResource(R.string.launcher_link_code)) }
        if (visible) androidx.compose.foundation.text.selection.SelectionContainer { Text(value) }
    }
}
