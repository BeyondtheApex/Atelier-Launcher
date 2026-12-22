package dev.atelier.launcher

import android.content.ClipData
import android.content.ClipboardManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.os.Build
import android.os.IBinder
import android.os.Process
import android.widget.Toast
import androidx.compose.foundation.layout.*
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.semantics
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.*
import rikka.shizuku.Shizuku

private const val REQUEST = 4107

private const val MANAGER = "moe.shizuku.privileged.api"

private fun openManager(context: Context): Int {
    val intent = context.packageManager.getLaunchIntentForPackage(MANAGER) ?: return R.string.palette_install
    return try {
        context.startActivity(intent)
        R.string.palette_start
    } catch (_: Exception) {
        R.string.palette_open_failed
    }
}

private suspend fun requestColorGrant(context: Context, progress: (Int) -> Unit): Int {
    if (!Shizuku.pingBinder()) return R.string.palette_offline
    if (Shizuku.isPreV11() || Shizuku.getVersion() < 11) return R.string.palette_version
    if (Shizuku.checkSelfPermission() != PackageManager.PERMISSION_GRANTED) {
        if (Shizuku.shouldShowRequestPermissionRationale()) return R.string.palette_denied
        progress(R.string.palette_confirm)
        val answered = CompletableDeferred<Boolean>()
        val listener = Shizuku.OnRequestPermissionResultListener { code, result ->
            if (code == REQUEST) answered.complete(result == PackageManager.PERMISSION_GRANTED)
        }
        Shizuku.addRequestPermissionResultListener(listener)
        try {
            Shizuku.requestPermission(REQUEST)
            when (withTimeoutOrNull(60000) { answered.await() }) {
                null -> return R.string.palette_timeout
                false -> return R.string.palette_denied
                true -> Unit
            }
        } finally {
            Shizuku.removeRequestPermissionResultListener(listener)
        }
    }
    if (SystemPalette.granted(context)) return R.string.palette_enabled
    progress(R.string.palette_wait)
    val args = Shizuku.UserServiceArgs(ComponentName(context, ColorGrantService::class.java))
        .daemon(false).processNameSuffix("color_grant").version(2)
    val service = CompletableDeferred<IBinder?>()
    val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName, binder: IBinder?) { service.complete(binder) }
        override fun onServiceDisconnected(name: ComponentName) { service.complete(null) }
    }
    try {
        Shizuku.bindUserService(args, connection)
        val binder = withTimeoutOrNull(10000) { service.await() } ?: return R.string.palette_service_failed
        if (!binder.pingBinder()) return R.string.palette_service_failed
        val succeeded = withContext(Dispatchers.IO) {
            IColorGrant.Stub.asInterface(binder).grant(Process.myUserHandle().hashCode())
        }
        return if (succeeded && SystemPalette.granted(context)) R.string.palette_enabled else R.string.palette_failed
    } finally {
        runCatching { Shizuku.unbindUserService(args, connection, true) }
    }
}

@Composable
internal fun ColorPermission() {
    if (Build.VERSION.SDK_INT < 31) return
    val context = LocalContext.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val scope = rememberCoroutineScope()
    var granted by remember { mutableStateOf(SystemPalette.granted(context)) }
    var ready by remember { mutableStateOf(false) }
    var message by remember { mutableIntStateOf(0) }
    var request by remember { mutableStateOf<Job?>(null) }
    val busy = request != null
    fun refresh() {
        val now = SystemPalette.granted(context)
        if (now && !granted) {
            scope.launch(Dispatchers.IO) { ProfileTheme.apply(context) }
            message = 0
        }
        granted = now
    }
    DisposableEffect(Unit) {
        val connected = Shizuku.OnBinderReceivedListener {
            ready = Shizuku.pingBinder()
            if (ready && request == null) message = 0
        }
        val disconnected = Shizuku.OnBinderDeadListener {
            ready = false
            request?.cancel()
            message = R.string.palette_offline
        }
        Shizuku.addBinderDeadListener(disconnected)
        Shizuku.addBinderReceivedListenerSticky(connected)
        onDispose {
            Shizuku.removeBinderReceivedListener(connected)
            Shizuku.removeBinderDeadListener(disconnected)
        }
    }
    LaunchedEffect(lifecycle) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            while (isActive) {
                refresh()
                delay(1500)
            }
        }
    }
    fun authorize() {
        refresh()
        if (granted || busy) return
        if (!ready || !Shizuku.pingBinder() || message == R.string.palette_denied) {
            val denied = message == R.string.palette_denied && ready
            val opened = openManager(context)
            message = if (denied && opened == R.string.palette_start) R.string.palette_check_manager else opened
            Toast.makeText(context, message, Toast.LENGTH_SHORT).show()
            return
        }
        message = R.string.palette_wait
        request = scope.launch(start = CoroutineStart.LAZY) {
            try {
                message = requestColorGrant(context) { message = it }
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (error: Exception) {
                android.util.Log.w("ColorPermission", "Shizuku grant failed", error)
                message = if (Shizuku.pingBinder()) R.string.palette_failed else R.string.palette_offline
            } finally {
                refresh()
                request = null
            }
        }
        request?.start()
    }
    val button = when {
        granted -> R.string.palette_enabled
        busy -> R.string.palette_wait
        !ready || message == R.string.palette_denied -> R.string.palette_open
        else -> R.string.palette_button
    }
    var show by remember { mutableStateOf(false) }
    LaunchedEffect(granted) { if (granted) show = false }
    Button(onClick = { show = true }, enabled = !granted, modifier = Modifier.fillMaxWidth()) {
        Text(stringResource(if (granted) R.string.palette_enabled else R.string.palette_authorize))
    }
    if (show) WorkspaceDialog(
        onDismissRequest = { show = false },
        title = { Text(stringResource(R.string.palette_title)) },
        text = {
            Column {
                Text(stringResource(if (message != 0) message else R.string.palette_note),
                    Modifier.semantics { liveRegion = LiveRegionMode.Polite })
                TextButton(onClick = ::authorize, enabled = !busy) { Text(stringResource(button)) }
                TextButton(onClick = {
                    val command = "adb shell pm grant --user " + Process.myUserHandle().hashCode() +
                        " " + context.packageName + " " + SystemPalette.PERMISSION
                    context.getSystemService(ClipboardManager::class.java)
                        .setPrimaryClip(ClipData.newPlainText("ADB", command))
                    Toast.makeText(context, R.string.palette_copied, Toast.LENGTH_SHORT).show()
                }) { Text(stringResource(R.string.palette_copy)) }
            }
        },
        confirmButton = { TextButton(onClick = { show = false }) { Text(stringResource(android.R.string.cancel)) } }
    )
}
