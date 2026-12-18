package dev.flutterlauncher.home

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp

@Composable
internal fun IdentityPicker(items: List<RemoteIdentity>, chosen: String, title: Int, enabled: Boolean, select: (String) -> Unit) {
    var expanded by remember { mutableStateOf(false) }
    val current = items.find { it.id == chosen }
    Box {
        OutlinedButton(onClick = { expanded = true }, enabled = enabled && items.isNotEmpty(),
            modifier = Modifier.fillMaxWidth()) {
            Text((current?.let { if (it.ssh) it.label else "@"+it.label } ?: stringResource(title)) + "  ▾")
        }
        DropdownMenu(expanded, onDismissRequest = { expanded = false }) {
            items.forEach { item ->
                DropdownMenuItem(text = { Text(if (item.ssh) item.label + " · " + item.fingerprint.take(15) else "@"+item.label) },
                    onClick = { expanded = false; select(item.id) })
            }
            DropdownMenuItem(text = { Text(stringResource(R.string.remote_none)) },
                onClick = { expanded = false; select("") })
        }
    }
}

@Composable
internal fun AccountPicker(state: GitState) = with(state) {
    IdentityPicker(identities.filterNot { it.ssh }, accountId, R.string.remote_choose_account, !busy) {
        accountId = it
        token = ""
        inspected = null
    }
}

@Composable
private fun RepositoryFields(details: RepositoryDetails, editable: Boolean, busy: Boolean,
    edit: (RepositoryDetails) -> Unit) {
    val field = Modifier.fillMaxWidth().padding(top = 6.dp)
    OutlinedTextField(details.description, { edit(details.copy(description = it)) },
        modifier = field, singleLine = true, readOnly = !editable, enabled = !busy,
        label = { Text(stringResource(R.string.remote_description)) })
    OutlinedTextField(details.homepage, { edit(details.copy(homepage = it)) },
        modifier = field, singleLine = true, readOnly = !editable, enabled = !busy,
        label = { Text(stringResource(R.string.remote_homepage)) },
        placeholder = { Text("https://…") }, isError = editable && !details.validHomepage)
    if (editable && !details.validHomepage) Text(stringResource(R.string.remote_bad_homepage),
        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
}

@Composable
internal fun ProjectRemotes(state: GitState, info: GitInfo, credentials: @Composable () -> Unit) = with(state) {
    val adding = addingRemote
    var creating by remember(info.remote, info.url, adding) { mutableStateOf(false) }
    var repoName by remember { mutableStateOf("") }
    var newDetails by remember(info.remote, info.url) { mutableStateOf(RepositoryDetails()) }
    var privateRepo by remember { mutableStateOf(true) }
    var confirm by remember { mutableIntStateOf(0) }
    val endpoint = runCatching { GitEndpoint.parse(url) }.getOrNull()
    val path = endpoint?.githubPath
    val account = identities.firstOrNull { it.id == accountId && !it.ssh }
    val valid = ProjectGit.validRemote(remoteName) && (!adding || remoteName !in info.remotes)
    val existing = inspected?.takeIf { it.path.equals(path, true) && account != null }
    val canCreate = url.isBlank() && (info.url.isBlank() || adding)
    WorkspaceSection(R.string.git_remote) {
        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            info.remotes.forEach { name ->
                FilterChip(!adding && name == info.remote, onClick = {
                    refresh { project!!.select(name) }
                }, enabled = !busy, label = { Text(name) })
            }
            if (info.url.isNotBlank()) TextButton(enabled = !busy, onClick = {
                addingRemote = true
                remoteName = generateSequence(2) { it + 1 }.map { "remote$it" }.first { it !in info.remotes }
                url = ""
                token = ""
                keyId = ""
                accountId = ""
                inspected = null
            }) { Text(stringResource(R.string.remote_add)) }
        }
        if (adding || info.url.isEmpty()) OutlinedTextField(remoteName, { remoteName = it.trim() }, singleLine = true,
            enabled = !busy, isError = !valid, modifier = Modifier.fillMaxWidth(), label = { Text(stringResource(R.string.remote_name)) })
        if (canCreate) FilterChip(creating, { creating = !creating }, { Text(stringResource(R.string.remote_create)) }, enabled = !busy)
        if (!canCreate || !creating) OutlinedTextField(url, {
            if (url != it) { keyId = ""; accountId = ""; token = ""; inspected = null }
            url = it
        }, enabled = !busy, singleLine = true, modifier = Modifier.fillMaxWidth().padding(vertical = 6.dp),
            label = { Text(stringResource(R.string.git_url)) }, placeholder = { Text("https://…  /  git@…") })
        if (url.isNotBlank()) credentials()
        if (url.isNotBlank() || !adding && info.url.isNotBlank()) {
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(enabled = !busy && valid && endpoint != null && (endpoint.ssh != true || keyId.isNotBlank()), onClick = {
                    refresh(R.string.git_saved) { project!!.remote(remoteName, url, auth(), info) }
                }) { Text(stringResource(R.string.remote_save)) }
                if (!adding && info.url.isNotBlank()) TextButton(enabled = !busy, onClick = { confirm = R.string.remote_disconnect }) {
                    Text(stringResource(R.string.remote_disconnect))
                }
            }
        }
    }
    if (created.isNotEmpty()) Text(stringResource(R.string.remote_created, created))
    if (canCreate && creating || path != null && info.url == url && !adding) {
        WorkspaceSection(if (canCreate) R.string.remote_create else R.string.remote_visibility) {
            if (canCreate || endpoint?.ssh == true) AccountPicker(state)
            if (canCreate) {
                Text(stringResource(R.string.remote_create_hint))
                OutlinedTextField(repoName, { repoName = it.trim() }, singleLine = true, enabled = !busy,
                    modifier = Modifier.fillMaxWidth(), label = { Text(stringResource(R.string.remote_repo_name)) })
                RepositoryFields(newDetails, true, busy) { newDetails = it }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    FilterChip(privateRepo, { privateRepo = true }, { Text(stringResource(R.string.remote_private)) }, enabled = !busy)
                    FilterChip(!privateRepo, { privateRepo = false }, { Text(stringResource(R.string.remote_public)) }, enabled = !busy)
                }
                Button(enabled = valid && !busy && account != null && GitHub.validName(repoName) && newDetails.validHomepage,
                    onClick = { confirm = R.string.remote_create }) { Text(stringResource(R.string.remote_create)) }
            } else if (path != null) {
                Text(path)
                OutlinedButton(enabled = account != null && !busy, onClick = {
                    task { inspected = GitHub.inspect(vault, accountId, path) }
                }) { Text(stringResource(R.string.remote_inspect)) }
                existing?.let { repo ->
                    var draft by remember(repo.path, repo.details, accountId) { mutableStateOf(repo.details) }
                    Text(stringResource(if (repo.privateRepo) R.string.remote_private else R.string.remote_public))
                    if (repo.defaultBranch.isNotBlank()) Text(stringResource(R.string.remote_default_branch, repo.defaultBranch))
                    RepositoryFields(draft, repo.admin, busy) { draft = it }
                    if (repo.admin) {
                        val dirty = draft != repo.details
                        if (dirty) {
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                Button(enabled = !busy && (draft.validHomepage || draft.homepage == repo.details.homepage),
                                    onClick = {
                                        val input = draft
                                        task(R.string.git_saved) {
                                            val result = GitHub.updateDetails(vault, accountId, repo, input)
                                            inspected = result
                                            draft = result.details
                                        }
                                    }) { Text(stringResource(R.string.remote_save_details)) }
                                TextButton(enabled = !busy, onClick = { draft = repo.details }) { Text(stringResource(R.string.ui_cancel)) }
                            }
                        }
                        val action = if (repo.privateRepo) R.string.remote_make_public else R.string.remote_make_private
                        OutlinedButton(enabled = !busy && !dirty, onClick = { confirm = action }) { Text(stringResource(action)) }
                    } else Text(stringResource(R.string.remote_readonly))
                }
            }
        }
    }
    if (confirm != 0) {
        val action = confirm
        val target = when (action) {
            R.string.remote_create -> account?.label.orEmpty() + "/" + repoName
            R.string.remote_disconnect -> info.remote + "\n" + info.url
            else -> existing?.path.orEmpty()
        }
        val publish = action == R.string.remote_make_public || action == R.string.remote_create && !privateRepo
        WorkspaceDialog(onDismissRequest = { confirm = 0 }, title = { Text(stringResource(action)) },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    Text(target, style = MaterialTheme.typography.titleMedium)
                    if (action == R.string.remote_create) {
                        if (newDetails.description.isNotBlank()) Text(newDetails.description)
                        if (newDetails.homepage.isNotBlank()) Text(newDetails.homepage)
                    }
                    Text(stringResource(when {
                        action == R.string.remote_disconnect -> R.string.remote_keep
                        publish -> R.string.remote_public_warning
                        else -> R.string.remote_private
                    }))
                }
            }, dismissButton = { Close { confirm = 0 } },
            confirmButton = { Button(enabled = action == R.string.remote_disconnect || account != null &&
                (action == R.string.remote_create || existing != null), onClick = {
                confirm = 0
                when (action) {
                    R.string.remote_disconnect -> refresh { project!!.remote(info.remote, "", auth(), info) }
                    R.string.remote_create -> refresh(R.string.git_saved) {
                        val newRepo = GitHub.create(vault, accountId, repoName, privateRepo, newDetails)
                        created = newRepo.url
                        project!!.remote(remoteName, newRepo.url, auth(), info)
                    }
                    else -> task(R.string.git_saved) {
                        inspected = GitHub.changeVisibility(vault, accountId, requireNotNull(existing))
                    }
                }
            }) { Text(stringResource(action)) } })
    }
}
