package dev.flutterlauncher.home

import android.text.format.Formatter
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
internal fun ModelSearchSettings() {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var provider by remember { mutableStateOf(AgentWeb.provider(context)) }
    var address by remember { mutableStateOf(AgentWeb.instance(context)) }
    var key by remember { mutableStateOf("") }
    var hasKey by remember(provider) { mutableStateOf(AgentWeb.hasKey(context, provider)) }
    var expanded by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf("") }
    fun save(clear: Boolean) {
        if (busy) return
        val selectedProvider = provider
        val endpoint = address
        val secret = if (clear) "" else key
        busy = true
        message = ""
        scope.launch {
            try {
                hasKey = withContext(Dispatchers.IO) {
                    AgentWeb.save(context, selectedProvider, endpoint, secret, clear)
                    AgentWeb.hasKey(context, selectedProvider)
                }
                key = ""
                message = context.getString(R.string.agent_tools_saved)
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (failure: Exception) {
                message = failure.localizedMessage ?: context.getString(R.string.resource_unavailable)
            } finally {
                busy = false
            }
        }
    }
    WorkspaceSection(R.string.agent_web_search) {
        Column(Modifier.fillMaxWidth().padding(top = 4.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Box {
                OutlinedButton(enabled = !busy, onClick = { expanded = true }) { Text(provider.name) }
                DropdownMenu(expanded, { expanded = false }) {
                    for (choice in AgentWeb.Provider.entries) {
                        DropdownMenuItem(text = { Text(choice.name) }, onClick = {
                            provider = choice
                            key = ""
                            message = ""
                            expanded = false
                        })
                    }
                }
            }
            if (provider == AgentWeb.Provider.SearXNG) {
                OutlinedTextField(address, { address = it }, Modifier.fillMaxWidth(), enabled = !busy, singleLine = true,
                    label = { Text(stringResource(R.string.agent_search_endpoint)) })
            } else {
                OutlinedTextField(key, { key = it }, Modifier.fillMaxWidth(), enabled = !busy, singleLine = true,
                    label = { Text(stringResource(if (hasKey) R.string.agent_search_replace_key else R.string.agent_search_api_key)) },
                    visualTransformation = PasswordVisualTransformation())
            }
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(enabled = !busy, onClick = { save(false) }) { Text(stringResource(R.string.agent_search_save)) }
                if (provider != AgentWeb.Provider.SearXNG && hasKey) {
                    TextButton(enabled = !busy, onClick = { save(true) }) { Text(stringResource(R.string.agent_search_remove_key)) }
                }
            }
            if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
            if (message.isNotEmpty()) Text(message, style = MaterialTheme.typography.bodySmall)
        }
    }
}

@Composable
internal fun ModelReferenceSettings() {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var info by remember { mutableStateOf<ReferenceLibrary.Info?>(null) }
    var busy by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf("") }
    suspend fun load(action: (() -> Unit)? = null) {
        if (busy) return
        busy = true
        message = ""
        try {
            info = withContext(Dispatchers.IO) {
                action?.invoke()
                ReferenceLibrary.info(context)
            }
            if (action != null) message = context.getString(R.string.agent_tools_saved)
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (failure: Exception) {
            message = failure.localizedMessage ?: context.getString(R.string.resource_unavailable)
        } finally {
            busy = false
        }
    }
    val pick = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) scope.launch { load { ReferenceLibrary.install(context, uri) } }
    }
    LaunchedEffect(Unit) { load() }
    WorkspaceSection(R.string.agent_reference_title) {
        info?.let {
            Text((it.name ?: stringResource(R.string.agent_reference_builtin)) + " · " + Formatter.formatFileSize(context, it.bytes))
            Text(stringResource(R.string.agent_reference_version, it.files, it.version.take(12)), style = MaterialTheme.typography.bodySmall)
        }
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(enabled = !busy, onClick = { pick.launch(arrayOf("*/*")) }) { Text(stringResource(R.string.agent_reference_import)) }
            if (info?.name != null) {
                TextButton(enabled = !busy, onClick = { scope.launch { load { ReferenceLibrary.reset(context) } } }) {
                    Text(stringResource(R.string.agent_reference_restore))
                }
            }
        }
        if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
        if (message.isNotEmpty()) Text(message, style = MaterialTheme.typography.bodySmall)
    }
}
