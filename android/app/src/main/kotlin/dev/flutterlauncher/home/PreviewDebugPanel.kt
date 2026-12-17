package dev.flutterlauncher.home

import android.Manifest
import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.pm.PackageManager
import android.os.Build
import android.os.PersistableBundle
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.core.net.toUri
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal class PreviewDebugPanel(private val activity: Activity, private val current: () -> Any?,
                                 private val describe: (String?) -> Map<String, Any>) {
    var visible by mutableStateOf(false)
    private var permissionCallback: ((Boolean) -> Unit)? = null

    fun permissionResult(request: Int, grants: IntArray) {
        if (request != REQUEST_LAN) return
        val callback = permissionCallback
        permissionCallback = null
        callback?.invoke(grants.firstOrNull() == PackageManager.PERMISSION_GRANTED)
    }

    private fun copy(label: String, value: String, sensitive: Boolean = false) {
        val clip = ClipData.newPlainText(label, value)
        if (sensitive) clip.description.extras = PersistableBundle().apply { putBoolean("android.content.extra.IS_SENSITIVE", true) }
        activity.getSystemService(ClipboardManager::class.java).setPrimaryClip(clip)
    }

    @Composable fun Content() {
        val scope = rememberCoroutineScope()
        var info by remember { mutableStateOf<Map<String, Any>?>(null) }
        var choices by remember { mutableStateOf(listOf(DebugAddress(DEBUG_LOOPBACK, ""))) }
        var expanded by remember { mutableStateOf(false) }
        var busy by remember { mutableStateOf(false) }
        var message by remember { mutableStateOf("") }
        val preview = current()
        val uri = info?.get("uri") as? String
        val host = uri?.toUri()?.host ?: DEBUG_LOOPBACK
        fun connect(selected: String?) {
            busy = true
            scope.launch {
                try {
                    if (selected != null && selected != DEBUG_LOOPBACK &&
                        withContext(Dispatchers.IO) { debugAddresses().none { it.ip == selected } }) {
                        message = activity.getString(R.string.debug_address_gone)
                        return@launch
                    }
                    current() ?: error(activity.getString(R.string.ui_waiting_for_first_frame))
                    info = null
                    info = withContext(Dispatchers.IO) { describe(selected) }
                    message = ""
                } catch (cancel: CancellationException) { throw cancel }
                catch (failure: Exception) { message = failure.localizedMessage.orEmpty() }
                finally { busy = false }
            }
        }
        fun select(ip: String) {
            expanded = false
            if (ip != DEBUG_LOOPBACK && Build.VERSION.SDK_INT >= 37 &&
                activity.checkSelfPermission(Manifest.permission.ACCESS_LOCAL_NETWORK) != PackageManager.PERMISSION_GRANTED) {
                permissionCallback = { granted ->
                    if (granted) connect(ip) else message = activity.getString(R.string.debug_lan_permission)
                }
                activity.requestPermissions(arrayOf(Manifest.permission.ACCESS_LOCAL_NETWORK), REQUEST_LAN)
            } else connect(ip)
        }
        LaunchedEffect(preview) { connect(null) }
        DisposableEffect(Unit) { onDispose { permissionCallback = null } }
        WorkspaceDialog(onDismissRequest = { visible = false }, title = { Text(stringResource(R.string.ui_preview_debug_connection)) },
            text = {
                Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(stringResource(R.string.debug_local_address), style = MaterialTheme.typography.labelMedium)
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Box(Modifier.weight(1f)) {
                            OutlinedButton(onClick = {
                                scope.launch {
                                    try { choices = withContext(Dispatchers.IO) { debugAddresses() } }
                                    catch (cancel: CancellationException) { throw cancel }
                                    catch (failure: Exception) {
                                        choices = listOf(DebugAddress(DEBUG_LOOPBACK, ""))
                                        message = failure.localizedMessage.orEmpty()
                                    }
                                    expanded = true
                                }
                            }, enabled = !busy) {
                                Text(host, Modifier.weight(1f), fontFamily = FontFamily.Monospace)
                                Text("▾")
                            }
                            DropdownMenu(expanded, { expanded = false }, modifier = Modifier.heightIn(max = 280.dp)) {
                                choices.forEach { address ->
                                    DropdownMenuItem(text = {
                                        Column {
                                            Text(address.ip, fontFamily = FontFamily.Monospace)
                                            Text(address.network.ifEmpty { stringResource(R.string.debug_this_device) },
                                                style = MaterialTheme.typography.labelSmall)
                                        }
                                    }, onClick = { select(address.ip) })
                                }
                            }
                        }
                        CopyButton(R.string.debug_copy_ip, host, enabled = !busy && uri != null)
                    }
                    if (uri != null && !busy) {
                        DebugValue(R.string.debug_service_link, R.string.debug_copy_link, uri, true)
                        if (host == DEBUG_LOOPBACK) (info?.get("forward") as? String)?.let {
                            DebugValue(R.string.debug_adb_forward, R.string.debug_copy_forward, it)
                        }
                    }
                    if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
                    if (message.isNotEmpty()) Text(message, color = MaterialTheme.colorScheme.error)
                }
            }, confirmButton = { TextButton(onClick = { visible = false }) { Text(stringResource(R.string.ui_done)) } })
    }

    @Composable private fun DebugValue(title: Int, action: Int, value: String, sensitive: Boolean = false) {
        Text(stringResource(title), style = MaterialTheme.typography.labelMedium)
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(value, Modifier.weight(1f), style = MaterialTheme.typography.bodySmall, fontFamily = FontFamily.Monospace)
            CopyButton(action, value, sensitive)
        }
    }

    @Composable private fun CopyButton(action: Int, value: String, sensitive: Boolean = false, enabled: Boolean = true) {
        val label = stringResource(action)
        IconButton(onClick = { copy(label, value, sensitive) }, enabled = enabled) {
            Icon(painterResource(R.drawable.studio_copy), label, Modifier.size(18.dp))
        }
    }

    private companion object { const val REQUEST_LAN = 7442 }
}
