package dev.flutterlauncher.home

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModelProvider

class PackagesActivity : ComponentActivity() {
    private val model by lazy { ViewModelProvider(this)[PackagesState::class.java] }
    private val project get() = intent.getStringExtra("project")
    private val picker = registerForActivityResult(ActivityResultContracts.OpenDocument()) { it?.let(model::import) }
    private lateinit var shell: WorkspaceWindow

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        model.start(project)
        shell = WorkspaceWindow(this) { Screen() }
        if (project != null) shell.title(getString(R.string.ui_project_dependencies))
        shell.action(R.drawable.studio_plus, R.string.ui_import_package_zip, true) { if (!model.busy) picker.launch(arrayOf("application/zip")) }
        ManagerWindow.installShell(this, shell)
    }

    @Composable private fun Screen() {
        LaunchedEffect(model.projectName) {
            shell.subtitle(if (project == null) getString(R.string.studio_packages_intro) else model.projectName)
        }
        val close = { model.prompt = null }
        Column(Modifier.verticalScroll(rememberScrollState()).padding(horizontal = 10.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(7.dp)) {
            if (model.busy) LinearProgressIndicator(Modifier.fillMaxWidth())
            if (model.message.isNotEmpty()) Text(model.message, style = MaterialTheme.typography.bodySmall)
            if (project != null) {
                WorkspaceSection(R.string.shared_title) {
                    WorkspaceRow(R.drawable.studio_plus, stringResource(R.string.shared_create),
                        stringResource(R.string.shared_help), { if (!model.busy) model.prompt = PackagePrompt.CreateShared })
                }
                for (used in listOf(true, false)) {
                    val packages = model.shared.filter { it.used == used }
                    if (packages.isNotEmpty()) WorkspaceSection(if (used) R.string.source_used else R.string.source_extra) {
                        Text(stringResource(R.string.source_edit), style = MaterialTheme.typography.labelMedium)
                        for (item in packages) Row(verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
                            Box(Modifier.weight(1f)) {
                                WorkspaceRow(R.drawable.studio_box, item.name, "packages/" + item.name,
                                    { if (!model.busy) model.prompt = item })
                            }
                            Checkbox(item.linked, { model.grant(item, it) }, enabled = !model.busy)
                        }
                    }
                }
            }
            WorkspaceSection(R.string.workspace_packages_section) {
                model.releases.forEach { release ->
                    WorkspaceRow(R.drawable.studio_box, release.name(), release.version(), {
                        if (!model.busy) model.prompt = PackagePrompt.Release(release)
                    }, if (model.locked[release.name()] == release.version()) stringResource(R.string.studio_package_used) else "")
                }
            }
            WorkspaceSection(R.string.workspace_caps_dep) {
                WorkspaceRow(R.drawable.studio_grid, stringResource(R.string.ui_browse_built_in_capabilities), stringResource(R.string.studio_catalog_summary), model::catalog)
                if (project != null && project != ProfileStore.BUILTIN) {
                    WorkspaceRow(R.drawable.studio_lock, stringResource(R.string.ui_check_native_dependencies), stringResource(R.string.studio_check_summary), model::compatibility)
                    WorkspaceRow(R.drawable.studio_box, stringResource(R.string.ui_publish_workspace_package), stringResource(R.string.studio_publish_summary), {
                        if (!model.busy) model.prompt = PackagePrompt.Directory(null)
                    })
                    WorkspaceRow(R.drawable.studio_refresh, stringResource(R.string.ui_resolve_dependencies), stringResource(R.string.studio_resolve_summary), {
                        model.plan("packages.resolve", null, null)
                    })
                }
            }
        }
        when (val prompt = model.prompt) {
            null -> Unit
            PackagePrompt.CreateShared -> {
                var name by rememberSaveable { mutableStateOf("") }
                WorkspaceDialog(onDismissRequest = close, title = { Text(stringResource(R.string.shared_create)) },
                    text = { OutlinedTextField(name, { name = it }, singleLine = true, label = { Text("my_widgets") }) },
                    confirmButton = { Button(onClick = { model.create(name.trim()) }, enabled = name.isNotBlank()) {
                        Text(stringResource(R.string.shared_create))
                    } }, dismissButton = { Close(close) })
            }
            is PackagePrompt.Shared -> WorkspaceDialog(onDismissRequest = close, title = { Text(prompt.name) },
                text = { Column {
                    Text(stringResource(R.string.shared_help))
                    if (project != ProfileStore.BUILTIN) {
                        if (prompt.used) Option(R.string.ui_remove_direct_dependency) { model.plan("packages.remove", prompt.name, null) }
                        else Option(R.string.source_add) { model.plan("packages.addShared", prompt.name, null) }
                    }
                    Option(if (prompt.linked) R.string.source_unlink else R.string.shared_link) { model.grant(prompt, !prompt.linked) }
                } }, confirmButton = { Close(close) })
            is PackagePrompt.DeleteShared -> WorkspaceDialog(onDismissRequest = close,
                title = { Text(stringResource(R.string.shared_delete)) },
                text = { Text(stringResource(R.string.shared_delete_note, prompt.name)) },
                confirmButton = { Button(onClick = { model.deleteShared(prompt.name) }) { Text(stringResource(R.string.shared_delete)) } },
                dismissButton = { Close(close) })
            is PackagePrompt.Release -> {
                val item = prompt.item
                WorkspaceDialog(onDismissRequest = close, title = { Text(item.name()) }, text = {
                    Column {
                        Option(R.string.studio_package_info) { model.details(item) }
                        if (project != null && project != ProfileStore.BUILTIN) {
                            Option(R.string.ui_use_this_version) { model.plan("packages.add", item.name(), item.version()) }
                            Option(R.string.ui_remove_direct_dependency) { model.plan("packages.remove", item.name(), null) }
                            if (model.shared.none { it.name == item.name() } && !item.info().has("nativeRequirement"))
                                Option(R.string.shared_fork) { model.create(item.name(), item.version()) }
                            Option(R.string.ui_copy_package_source_to_workspace) { model.prompt = PackagePrompt.Directory(item) }
                        }
                    }
                }, confirmButton = { Close(close) })
            }
            is PackagePrompt.Catalog -> WorkspaceDialog(onDismissRequest = close, title = { Text(stringResource(R.string.ui_built_in_capabilities)) }, text = {
                LazyColumn { items(prompt.rows) { row ->
                    WorkspaceRow(R.drawable.studio_box, row["name"].toString(), row["version"].toString(), {
                        val body = buildString {
                            append(getString(R.string.ui_interface)).append(row["importUri"])
                            if ("implementation" in row) {
                                for ((label, key) in listOf(R.string.ui_android_implementation to "implementation", R.string.ui_dart_api to "dartInterfaceVersion",
                                    R.string.ui_supported_abis to "abis", R.string.ui_runtime_modes to "modes", R.string.ui_host_capabilities to "capabilities",
                                    R.string.ui_android_permissions to "permissions")) append(getString(label)).append(row[key])
                            }
                            append(getString(R.string.ui_license_locations)).append(row["licenses"])
                        }
                        model.prompt = PackagePrompt.Details(row["name"].toString() + " · " + row["version"], body)
                    })
                } }
            }, confirmButton = { Close(close) })
            is PackagePrompt.Details -> WorkspaceDialog(onDismissRequest = close, title = { Text(prompt.title) },
                text = { Text(prompt.body, Modifier.verticalScroll(rememberScrollState())) }, confirmButton = { Close(close) })
            is PackagePrompt.Directory -> {
                var path by rememberSaveable(prompt.release?.name()) { mutableStateOf("packages/" + prompt.release?.name().orEmpty()) }
                WorkspaceDialog(onDismissRequest = close, title = { Text(stringResource(if (prompt.release == null) R.string.ui_publish_workspace_package else R.string.ui_copy_package_source_to_workspace)) },
                    text = { OutlinedTextField(path, { path = it }, singleLine = true, label = { Text(stringResource(R.string.ui_package_directory)) }) },
                    confirmButton = { Button(onClick = { model.saveDirectory(prompt.release, path.trim()) }, enabled = path.isNotBlank()) {
                        Text(stringResource(if (prompt.release == null) R.string.ui_publish else R.string.ui_copy))
                    } }, dismissButton = { Close(close) })
            }
            is PackagePrompt.Plan -> WorkspaceDialog(onDismissRequest = close, title = { Text(stringResource(R.string.ui_confirm_dependency_changes)) },
                text = { Text(prompt.body, Modifier.verticalScroll(rememberScrollState())) }, confirmButton = {
                    Button(onClick = { model.apply(prompt) }) { Text(stringResource(R.string.ui_apply)) }
                }, dismissButton = { Close(close) })
        }
    }

    @Composable private fun Option(label: Int, onClick: () -> Unit) {
        TextButton(onClick = onClick) { Text(stringResource(label)) }
    }
}
