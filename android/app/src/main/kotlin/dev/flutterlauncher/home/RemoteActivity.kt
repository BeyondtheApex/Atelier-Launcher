package dev.flutterlauncher.home

import android.app.Application
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.*

internal class RemoteState(app: Application) : AndroidViewModel(app) {
    val vault = RemoteVault(app)
    private val config = app.getSharedPreferences("github-device", 0)
    var client by mutableStateOf(config.getString("client", BuildConfig.GITHUB_CLIENT_ID).orEmpty())
    var label by mutableStateOf("")
    var identities by mutableStateOf(emptyList<RemoteIdentity>())
    var code by mutableStateOf("")
    var busy by mutableStateOf(false)
    var error by mutableIntStateOf(0)
    private var job: Job? = null

    init { work {} }

    fun work(action: suspend () -> Unit) {
        if (busy) return
        busy = true
        error = 0
        job = viewModelScope.launch {
            try {
                identities = withContext(Dispatchers.IO) { action(); vault.list() }
            } catch (cancel: CancellationException) { throw cancel }
            catch (failure: RemoteFailure) { error = failure.messageId }
            catch (_: Exception) { error = R.string.remote_problem }
            finally { busy = false; code = "" }
        }
    }

    fun authorize() = work {
        config.edit().putString("client", client.trim()).apply()
        GitHub.authorize(client.trim(), vault) { code = it }
    }

    fun cancel() { job?.cancel() }
}

class RemoteActivity : ComponentActivity() {
    private val state by lazy { ViewModelProvider(this)[RemoteState::class.java] }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val shell = WorkspaceWindow(this) { Screen() }
        shell.title(getString(R.string.remote_center))
        ManagerWindow.installShell(this, shell)
    }

    private fun browse(url: String) {
        try { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url))) }
        catch (_: android.content.ActivityNotFoundException) { state.error = R.string.remote_browser }
    }

    private fun copy(content: String) {
        getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("Launcher", content))
    }

    @Composable private fun Screen() = with(state) {
        var remove by remember { mutableStateOf<RemoteIdentity?>(null) }
        var editClient by remember { mutableStateOf(client.isEmpty()) }
        remove?.let { item ->
            WorkspaceDialog(onDismissRequest = { remove = null },
                title = { Text(stringResource(R.string.remote_remove) + " · " + item.label) },
                text = { Text(stringResource(if (item.ssh) R.string.remote_key_warning else R.string.remote_forget_warning)) },
                dismissButton = { Close { remove = null } },
                confirmButton = { Button(onClick = { remove = null; work { vault.delete(item.id) } }) {
                    Text(stringResource(R.string.remote_remove))
                } })
        }
        Column(Modifier.verticalScroll(rememberScrollState()).padding(12.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
            if (error != 0) Text(stringResource(error), color = MaterialTheme.colorScheme.error)
            WorkspaceSection(R.string.remote_accounts) {
                identities.filterNot { it.ssh }.forEach { account ->
                    Row(Modifier.fillMaxWidth(), verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
                        Text("@" + account.label, Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
                        TextButton(enabled = !busy, onClick = { remove = account }) { Text(stringResource(R.string.remote_remove)) }
                    }
                    HorizontalDivider()
                }
                if (code.isNotEmpty()) {
                    Text(stringResource(R.string.remote_instructions))
                    SelectionContainer { Text(code, style = MaterialTheme.typography.headlineMedium) }
                    Text(GitHub.devicePage)
                    Button(onClick = { copy(code); browse(GitHub.devicePage) }) { Text(stringResource(R.string.remote_open)) }
                    TextButton(onClick = { cancel() }) { Text(stringResource(R.string.ui_cancel)) }
                } else {
                    if (editClient) {
                        Text(stringResource(R.string.remote_setup), style = MaterialTheme.typography.bodySmall)
                        OutlinedTextField(client, { client = it.trim() }, enabled = !busy, singleLine = true,
                            modifier = Modifier.fillMaxWidth(), label = { Text("GitHub OAuth Client ID") })
                        TextButton(onClick = { browse("https://github.com/settings/developers") }) {
                            Text(stringResource(R.string.remote_apps))
                        }
                    }
                    Text(stringResource(R.string.remote_scope), style = MaterialTheme.typography.bodySmall)
                    Button(enabled = !busy && client.matches(Regex("[a-zA-Z0-9_-]{1,100}")),
                        onClick = { authorize() }) { Text(stringResource(R.string.remote_login)) }
                    if (!editClient) TextButton(enabled = !busy, onClick = { editClient = true }) { Text("OAuth Client ID") }
                    if (identities.any { !it.ssh }) TextButton(onClick = { browse("https://github.com/settings/applications") }) {
                        Text(stringResource(R.string.remote_revoke))
                    }
                }
            }
            WorkspaceSection(R.string.remote_keys) {
                Text(stringResource(R.string.git_ssh_note), style = MaterialTheme.typography.bodySmall)
                identities.filter { it.ssh }.forEach { key ->
                    HorizontalDivider(Modifier.padding(vertical = 8.dp))
                    Text(key.label, style = MaterialTheme.typography.titleMedium)
                    SelectionContainer { Text(key.fingerprint, style = MaterialTheme.typography.bodySmall) }
                    Row {
                        OutlinedButton(onClick = { copy(key.publicKey) }) { Text(stringResource(R.string.git_copy)) }
                        TextButton(enabled = !busy, onClick = { remove = key }) { Text(stringResource(R.string.remote_remove)) }
                    }
                }
                OutlinedTextField(label, { if (it.length <= 64) label = it }, singleLine = true, enabled = !busy,
                    modifier = Modifier.fillMaxWidth(), label = { Text(stringResource(R.string.remote_label)) })
                Button(enabled = !busy && label.isNotBlank() && identities.none { it.ssh && it.label == label.trim() },
                    onClick = { work { vault.generate(label.trim()); label = "" } }) { Text(stringResource(R.string.git_generate)) }
            }
        }
    }
}
