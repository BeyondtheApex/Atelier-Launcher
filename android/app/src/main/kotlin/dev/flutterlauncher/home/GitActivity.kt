package dev.flutterlauncher.home

import android.app.Application
import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import java.util.*

internal class GitState(private val app: Application) : AndroidViewModel(app) {
    val connection = GitConnection(app)
    val prefs = app.getSharedPreferences("git-author", 0)
    var author by mutableStateOf(prefs.getString("name", "Launcher").orEmpty())
    var email by mutableStateOf(prefs.getString("email", "launcher@localhost").orEmpty())
    var url by mutableStateOf("")
    var branch by mutableStateOf("")
    var user by mutableStateOf("")
    var token by mutableStateOf("")
    val vault = RemoteVault(app)
    var identities by mutableStateOf(emptyList<RemoteIdentity>())
    var keyId by mutableStateOf("")
    var accountId by mutableStateOf("")
    var remoteName by mutableStateOf("origin")
    var addingRemote by mutableStateOf(false)
    var inspected by mutableStateOf<GitHubRepository?>(null)
    var created by mutableStateOf("")
    fun auth() = GitAuth(keyId, accountId, user.trim(), token)
    fun reloadIdentities() {
        viewModelScope.launch {
            try {
                identities = withContext(Dispatchers.IO) { vault.list() }
                if (identities.none { it.id == accountId }) inspected = null
            } catch (_: java.io.IOException) { error = app.getString(R.string.remote_problem) }
        }
    }
    var message by mutableStateOf("")
    var busy by mutableStateOf(false)
    var error by mutableStateOf("")
    var notice by mutableIntStateOf(0)
    var pin by mutableStateOf("")
    var page by mutableStateOf<GitPage?>(null)
    val conflictChoices = mutableStateMapOf<String, GitChoice>()
    var review by mutableStateOf<GitReview?>(null)
    var detail by mutableStateOf<Pair<String, List<GitChange>>?>(null)
    var limit = 30
    var retry: (() -> Unit)? = null
    var project: ProjectGit? = null
    var initialized by mutableStateOf(false)
    var started = false

    fun start(id: String?) {
        if (started) return
        started = true
        if (id != null) {
            project = ProjectGit(app, id)
            initialized = project!!.exists
            if (initialized) refresh() else branch = "main"
        }
    }

    fun refresh(success: Int = 0, action: () -> Unit = {}) = task(success) {
        action()
        val result = project!!.page(limit)
        initialized = true
        if (page?.info != result.info || page?.conflicts != result.conflicts) conflictChoices.clear()
        page = result
        if (url != result.info.url) token = ""
        url = result.info.url
        remoteName = result.info.remote
        addingRemote = false
        accountId = result.info.accountId
        keyId = result.info.keyId
        inspected = null
    }

    fun task(success: Int = 0, action: () -> Unit) {
        if (busy) return
        busy = true
        notice = 0
        error = ""
        viewModelScope.launch {
            try {
                withContext(Dispatchers.IO) { action() }
                notice = success
            } catch (cancel: CancellationException) { throw cancel }
            catch (e: RemoteFailure) { error = app.getString(e.messageId) }
            catch (e: Exception) {
                val reason = e.message.orEmpty()
                if (reason.startsWith("pin ") && reason.length == 68) {
                    pin = reason.substring(4)
                    retry = { task(success, action) }
                } else error = when (reason) {
                    "url" -> app.getString(R.string.git_invalid)
                    "tree" -> app.getString(R.string.git_tree)
                    "stale" -> app.getString(R.string.git_stale)
                    "stash-conflict" -> app.getString(R.string.git_stash_conflict)
                    "auth" -> app.getString(R.string.git_auth)
                    "host-key-changed" -> app.getString(R.string.git_mismatch)
                    else -> app.getString(R.string.git_error, reason.take(500))
                }
            } finally { busy = false }
        }
    }

    fun download() = task {
        val git = ProjectGit(app, UUID.randomUUID().toString())
        review = git.clone(url, branch.trim(), auth())
    }

    fun network(push: Boolean, info: GitInfo) = refresh(if (push) R.string.git_uploaded else R.string.git_checked) {
        if (url != info.url) throw java.io.IOException("stale")
        project!!.network(push, info, auth())
    }
}

class GitActivity : ComponentActivity() {
    private val state by lazy { ViewModelProvider(this)[GitState::class.java] }
    private val id get() = intent.getStringExtra("project")
    private val reviewLauncher = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        if (id == null && it.resultCode == RESULT_OK) finish()
        else if (id != null) state.refresh()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        state.start(id)
        val shell = WorkspaceWindow(this) { Screen() }
        shell.title(getString(if (id == null) R.string.git_clone else R.string.git_title))
        shell.subtitle(intent.getStringExtra("name").orEmpty())
        shell.action(R.drawable.studio_lock, R.string.remote_center, false) {
            startActivity(Intent(this, RemoteActivity::class.java))
        }
        ManagerWindow.installShell(this, shell)
    }

    override fun onResume() {
        super.onResume()
        state.reloadIdentities()
    }

    @Composable private fun Screen() = with(state) {
        var tab by rememberSaveable { mutableIntStateOf(0) }
        var confirmPush by remember { mutableStateOf(false) }
        val data = page
        val info = data?.info
        val files = detail
        LaunchedEffect(review, busy) {
            val ready = review ?: return@LaunchedEffect
            if (busy) return@LaunchedEffect
            reviewLauncher.launch(Intent(this@GitActivity, ProjectAccessActivity::class.java)
                .putExtra("review", ready.id).putExtra("replace", id)
                .putExtra("gitRevision", ready.revision).putExtra("gitSource", ready.source ?: url))
            review = null
        }
        BackHandler(files != null || busy) { if (!busy) detail = null }
        if (pin.isNotEmpty()) {
            val host = GitEndpoint.parse(url).host
            val hash = Base64.getEncoder().withoutPadding().encodeToString(pin.hexToByteArray())
            WorkspaceDialog(onDismissRequest = { pin = "" }, title = { Text(stringResource(R.string.git_trust)) },
                text = { SelectionContainer { Text(host + "\nSHA256:" + hash + "\n\n" + stringResource(R.string.git_trust_note)) } },
                confirmButton = { Button(onClick = {
                    connection.trust(host, pin)
                    pin = ""
                    retry?.invoke()
                    retry = null
                }) { Text(stringResource(R.string.git_accept)) } },
                dismissButton = { Close { pin = "" } })
        }
        if (confirmPush && info != null) WorkspaceDialog(onDismissRequest = { confirmPush = false },
            title = { Text(stringResource(R.string.git_upload)) },
            text = { Text(stringResource(R.string.git_push_note) + "\n\n" + info.url + "\n" + info.branch + " · " + info.head.take(8)) },
            confirmButton = { Button(onClick = { confirmPush = false; network(true, info) }) { Text(stringResource(R.string.git_upload)) } },
            dismissButton = { Close { confirmPush = false } })
        Column(Modifier.fillMaxSize().imePadding().padding(horizontal = 12.dp)) {
            if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
            if (error.isNotEmpty()) Text(error, color = MaterialTheme.colorScheme.error, modifier = Modifier.padding(8.dp))
            if (notice != 0) Text(stringResource(notice), color = MaterialTheme.colorScheme.primary, modifier = Modifier.padding(8.dp))
            if (files != null) {
                TextButton(onClick = { detail = null }) { Text("‹  " + files.first) }
                LazyColumn(contentPadding = PaddingValues(bottom = 72.dp)) { items(files.second) { Change(it, true) } }
                return@Column
            }
            if (data != null && info != null) {
                Box(Modifier.weight(1f).fillMaxWidth()) {
                    when (tab) {
                        0 -> GitChanges(state, data) { Patch(it) }
                        1 -> GitHistory(state, data)
                        2 -> GitSync(state, data, { tab = 3 }, { confirmPush = true }) { Credentials() }
                        else -> Column(Modifier.verticalScroll(rememberScrollState()).padding(vertical = 8.dp),
                            verticalArrangement = Arrangement.spacedBy(10.dp)) {
                            ProjectRemotes(state, info) { Credentials() }
                            WorkspaceSection(R.string.git_identity) {
                                Field(author, R.string.git_author) { author = it }
                                Field(email, R.string.git_mail) { email = it }
                                Text(stringResource(R.string.git_identity_note), style = MaterialTheme.typography.bodySmall)
                                Button(enabled = !busy && author.isNotBlank() && email.isNotBlank(), onClick = {
                                    task(R.string.git_saved) {
                                        prefs.edit().putString("name", author.trim()).putString("email", email.trim()).apply()
                                    }
                                }) { Text(stringResource(R.string.ui_save)) }
                            }
                        }
                    }
                }
                GitTabs(tab) { if (!busy) tab = it }
                return@Column
            }
            LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(top = 8.dp, bottom = 72.dp)) {
                when {
                        id == null -> item {
                            WorkspaceSection(R.string.git_repo) {
                                Address()
                                Field(branch, R.string.git_branch) { branch = it }
                                Credentials()
                                Button(onClick = { download() }, enabled = !busy && url.isNotBlank()) { Text(stringResource(R.string.git_download)) }
                            }
                        }
                        !initialized -> item {
                            WorkspaceSection(R.string.git_init) {
                                Text(stringResource(R.string.git_init_hint))
                                Field(branch, R.string.git_initial) { branch = it }
                                Button(enabled = !busy, onClick = { refresh { project!!.initialize(branch.trim()); initialized = true } }) {
                                    Text(stringResource(R.string.git_init))
                                }
                            }
                        }
                        else -> item {
                            TextButton(enabled = !busy, onClick = { refresh() }) { Text(stringResource(R.string.git_refresh)) }
                        }
                }
            }
        }
    }

    @Composable private fun Address() = with(state) {
        Field(url, R.string.git_url, "https://…  /  git@…") { if (it != url) { token = ""; keyId = ""; accountId = "" }; url = it }
    }

    @Composable private fun Credentials() = with(state) {
        val endpoint = runCatching { GitEndpoint.parse(url) }.getOrNull()
        val ssh = endpoint?.ssh ?: (url.startsWith("ssh://") || url.startsWith("git@"))
        if (ssh) {
            IdentityPicker(identities.filter { it.ssh }, keyId, R.string.remote_choose_key, !busy) { keyId = it }
        } else {
            if (endpoint?.githubPath != null) AccountPicker(state)
            if (accountId.isEmpty()) {
                Text(stringResource(R.string.git_https_note), style = MaterialTheme.typography.bodySmall)
                Field(user, R.string.git_account) { user = it }
                Field(token, R.string.git_token, secret = true) { token = it }
            }
        }
    }

    @Composable private fun Field(text: String, label: Int, hint: String = "", secret: Boolean = false, edit: (String) -> Unit) {
        OutlinedTextField(text, edit, enabled = !state.busy, singleLine = true, label = { Text(stringResource(label)) },
            placeholder = { Text(hint) }, modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
            visualTransformation = if (secret) PasswordVisualTransformation() else VisualTransformation.None)
    }

    @Composable private fun Change(change: GitChange, open: Boolean) {
        var expanded by remember(change) { mutableStateOf(open) }
        val kind = when (change.file.first()) { 'A' -> R.string.git_added; 'D' -> R.string.git_deleted; else -> R.string.git_modified }
        Column {
            WorkspaceRow(R.drawable.studio_file, change.file.drop(1), stringResource(kind), { expanded = !expanded })
            if (expanded) Patch(change)
        }
    }

    @Composable private fun Patch(change: GitChange) {
                val palette = MaterialTheme.colorScheme
                if (change.patch == "binary" || (!change.patch.contains("@@") && change.patch != "…"))
                    Text(stringResource(R.string.git_binary))
                else SelectionContainer {
                    Text(androidx.compose.ui.text.buildAnnotatedString {
                        for (line in change.patch.lineSequence().dropWhile { !it.startsWith("@@") && it != "…" }) {
                            val color = when (line.firstOrNull()) {
                                '+' -> palette.tertiaryContainer
                                '-' -> palette.errorContainer
                                else -> palette.surfaceVariant
                            }
                            pushStyle(androidx.compose.ui.text.SpanStyle(background = color))
                            append(line + "\n")
                            pop()
                        }
                    }, fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.bodySmall,
                        modifier = Modifier.fillMaxWidth().background(palette.surfaceVariant).padding(8.dp))
                }
    }
}
