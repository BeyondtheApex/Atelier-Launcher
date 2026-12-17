package dev.flutterlauncher.home

import android.content.Intent
import android.os.Bundle
import android.text.format.Formatter
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModelProvider

class BackupsActivity : ComponentActivity() {
    private val model by lazy { ViewModelProvider(this)[BackupState::class.java] }
    private val project get() = intent.getStringExtra("project")
    private lateinit var shell: WorkspaceWindow
    private var creating by mutableStateOf(false)
    private val open = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri -> uri?.let { model.inspect(null, it) } }
    private val save = registerForActivityResult(ActivityResultContracts.CreateDocument("application/zip")) { uri -> uri?.let(model::export) }

    fun agentProject() = project.takeIf { model.request == null && model.page?.installed == true }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        model.start(project, intent.getStringExtra("profile"), savedInstanceState)
        shell = WorkspaceWindow(this) { Screen() }
        ManagerWindow.installShell(this, shell)
    }
    override fun onSaveInstanceState(outState: Bundle) { super.onSaveInstanceState(outState); model.save(outState) }

    @Composable private fun Screen() {
        val page = model.page
        val draft = model.review
        var template by rememberSaveable { mutableStateOf(false) }
        var selected by rememberSaveable { mutableStateOf<String?>(null) }
        var clear by rememberSaveable { mutableStateOf(false) }
        LaunchedEffect(page, draft, model.request) {
            shell.clearActions()
            if (model.request != null) {
                shell.title(getString(R.string.ui_restore_review).trim())
                shell.subtitle(draft?.title.orEmpty())
                shell.addBack(model::cancel)
            } else if (project == null) {
                shell.title(getString(R.string.ui_backup_center))
                shell.subtitle(R.string.workspace_backups_intro)
                shell.action(R.drawable.studio_download, R.string.ui_restore_from_file, false) { if (!model.busy) open.launch(arrayOf("application/zip")) }
            } else {
                shell.title(getString(R.string.ui_storage_and_backups))
                shell.subtitle(listOfNotNull(page?.title, page?.profileName).joinToString(" / "))
                shell.addBack(::finish)
                if (page?.installed == true) shell.action(R.drawable.studio_plus, R.string.workspace_create_backup, true) { if (!model.busy) creating = true }
            }
        }
        LaunchedEffect(model.restored) { if (model.restored) setResult(RESULT_OK) }
        BackHandler(enabled = model.request != null) { if (!model.busy) model.cancel() }
        Column(Modifier.verticalScroll(rememberScrollState()).padding(horizontal = 10.dp, vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(7.dp)) {
            if (model.busy) LinearProgressIndicator(Modifier.fillMaxWidth())
            if (model.notice.isNotEmpty()) Text(model.notice)
            if (model.request != null) {
                if (draft != null) Review(draft)
                else if (!model.busy) {
                    TextButton(onClick = model::prepare) { Text(stringResource(R.string.ui_retry_restore)) }
                    TextButton(onClick = model::cancel) { Text(stringResource(R.string.ui_cancel_restore)) }
                }
            } else if (project == null) {
                WorkspaceSection(R.string.workspace_project_backups) {
                    model.groups.forEach { group -> WorkspaceRow(R.drawable.studio_archive, group.title,
                        stringResource(if (group.installed) R.string.studio_backup_local else R.string.studio_backup_removed), {
                            startActivity(Intent(this@BackupsActivity, BackupsActivity::class.java).putExtra("project", group.id))
                        }, group.count.toString() + stringResource(R.string.ui_backups)) }
                }
            } else if (page != null) {
                page.usage?.let { usage -> WorkspaceSection(R.string.ui_profile_storage_usage) {
                    Fact(R.string.studio_request_profile, page.profileName.orEmpty())
                    for ((label, key) in listOf(R.string.studio_user_files to "assetBytes", R.string.studio_databases to "databaseBytes",
                        R.string.studio_wall_files to "wallpaperBytes", R.string.ui_project_source to "sourceBytes",
                        R.string.studio_build_records to "buildBytes", R.string.studio_restore_points to "backupBytes", R.string.studio_cache_space to "cacheBytes")) {
                        Fact(label, Formatter.formatFileSize(this@BackupsActivity, (usage[key] as Number).toLong()))
                    }
                    TextButton(onClick = { clear = true }, enabled = !model.busy) { Text(stringResource(R.string.ui_clear_rebuildable_cache_and_unused_files)) }
                } }
                WorkspaceSection(R.string.workspace_points) {
                    if (page.points.isEmpty()) Text(stringResource(R.string.ui_no_backups_yet))
                    for (point in page.points) {
                        val mode = if (point["mode"] == "personal") R.string.ui_personal_restore_point else R.string.ui_shared_template
                        WorkspaceRow(R.drawable.studio_archive, point["name"]?.toString() ?: page.title,
                            ManagerWindow.timestamp(this@BackupsActivity, (point["createdMs"] as Number).toLong()), {
                                if (!model.busy) selected = point["id"] as String
                            }, stringResource(mode))
                    }
                }
            }
        }
        if (creating) WorkspaceDialog(onDismissRequest = { creating = false }, title = { Text(stringResource(R.string.workspace_create_backup)) },
            text = { Column {
                if (project == ProfileStore.BUILTIN) TextButton(onClick = { creating = false; model.createBuiltinFormal() }) {
                    Text(stringResource(R.string.backup_builtin_formal))
                }
                TextButton(onClick = { creating = false; model.create(true, emptyList()) }) { Text(stringResource(R.string.ui_create_restore_point)) }
                TextButton(onClick = { creating = false; template = true }) { Text(stringResource(R.string.ui_create_shared_template)) }
            } }, confirmButton = { Close { creating = false } })
        if (template) {
            var flags by rememberSaveable { mutableIntStateOf(0) }
            WorkspaceDialog(onDismissRequest = { template = false }, title = { Text(stringResource(R.string.ui_template_contents)) }, text = {
                Column {
                    listOf(R.string.ui_configuration_and_preferences, R.string.ui_widget_data_databases_files_and_pinned_shortcuts,
                        R.string.ui_original_wallpapers, R.string.ui_other_workspace_files).forEachIndexed { index, title ->
                        val toggle = { flags = flags xor (1 shl index) }
                        Row(verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
                            Checkbox((flags and (1 shl index)) != 0, { toggle() })
                            TextButton(onClick = toggle) { Text(stringResource(title)) }
                        }
                    }
                }
            }, confirmButton = { Button(onClick = { template = false; model.create(false, List(4) { (flags and (1 shl it)) != 0 }) }) { Text(stringResource(R.string.ui_create_template)) } },
                dismissButton = { Close { template = false } })
        }
        if (clear) WorkspaceDialog(onDismissRequest = { clear = false }, title = { Text(stringResource(R.string.ui_clear_rebuildable_cache_and_unused_files)) },
            text = { Text(page?.profileName.orEmpty()) }, confirmButton = { Button(onClick = { clear = false; model.clear() }) { Text(stringResource(android.R.string.ok)) } },
            dismissButton = { Close { clear = false } })
        val point = page?.points?.find { it["id"] == selected }
        if (point != null) WorkspaceDialog(onDismissRequest = { selected = null }, title = { Text(point["name"]?.toString() ?: page.title) }, text = {
            Column {
                for ((label, key) in listOf(R.string.studio_request_profile to "profiles", R.string.studio_widgets to "widgets", R.string.studio_wall_files to "photos",
                    R.string.studio_user_files to "assets", R.string.studio_databases to "databases")) Fact(label, point[key].toString())
            }
        }, confirmButton = { Button(onClick = { selected = null; model.inspect(point["id"] as String, null) }) {
            Text(stringResource(if (point["contents"] == "builtin-formal") R.string.restore_builtin_profiles else R.string.ui_restore_as_a_new_project))
        } },
            dismissButton = { TextButton(onClick = {
                selected = null
                val id = point["id"] as String
                model.point = id
                save.launch(page.title + "-" + id.take(8) + ".zip")
            }) { Text(stringResource(R.string.ui_export).trim()) } })
    }

    @Composable private fun Review(review: ProjectBackups.Review) {
        val summary = review.data
        WorkspaceSection(R.string.studio_restore_summary) {
            Fact(R.string.studio_archive_target, review.title)
            Fact(R.string.studio_request_profile, summary.profiles.toString())
            Fact(R.string.ui_configuration_and_preferences, summary.values.toString())
            Fact(R.string.studio_wall_files, summary.photos.size.toString())
            Fact(R.string.studio_user_files, summary.assets.size.toString())
            Fact(R.string.studio_databases, summary.databases.size.toString())
            if (review.missingPhotos != 0) Text(stringResource(R.string.missing_images, review.missingPhotos))
            if (summary.widgets != 0) Text(summary.widgets.toString() + stringResource(R.string.ui_widgets_need_rebinding_install_any_missing_widget))
            Text(stringResource(R.string.ui_system_permissions_follow_this_device_select_calendars))
            val grants = remember(review) { AccessStore(this@BackupsActivity).use { store ->
                val access = SystemAccess(this@BackupsActivity, store)
                review.capabilities.sources().map { (operation, owners) ->
                    val text = try {
                        val state = access.status(operation, review.capabilities)
                        state["permission"]?.let { " · " + it + getString(if (state["system"] == "granted") R.string.ui_allowed else R.string.ui_permission_needed) }.orEmpty()
                    } catch (_: HostError) { getString(R.string.ui_unavailable_in_this_host) }
                    operation + " · " + owners.joinToString(getString(R.string.studio_list_separator)) + text
                }
            } }
            grants.forEach { Text(it, style = MaterialTheme.typography.bodySmall) }
            Text(stringResource(R.string.access_explanation), style = MaterialTheme.typography.bodySmall)
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp, androidx.compose.ui.Alignment.End)) {
            TextButton(enabled = !model.busy, onClick = model::cancel) { Text(stringResource(R.string.ui_cancel_restore)) }
            Button(enabled = !model.busy, onClick = model::commit) {
                Text(stringResource(if (review.formalOnly) R.string.restore_builtin_profiles else R.string.ui_restore_as_a_new_project))
            }
        }
    }
    @Composable private fun Fact(label: Int, value: String) {
        Row(Modifier.fillMaxWidth().padding(vertical = 4.dp), horizontalArrangement = Arrangement.SpaceBetween) {
            Text(stringResource(label), Modifier.weight(1f), style = MaterialTheme.typography.bodySmall)
            Text(value, style = MaterialTheme.typography.bodyMedium)
        }
    }
}
