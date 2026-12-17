package dev.flutterlauncher.home

import android.content.Intent
import android.os.Bundle
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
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

class ProjectAccessActivity : ComponentActivity() {
    companion object { const val REVIEW_FAILED = RESULT_FIRST_USER }
    private val model by lazy { ViewModelProvider(this)[ProjectAccessState::class.java] }
    private val store by lazy { AccessStore(this) }
    private val access by lazy { SystemAccess(this, store) }
    private lateinit var shell: WorkspaceWindow
    private var grantVersion by mutableIntStateOf(0)
    private var grantError by mutableStateOf("")

    private val requestGrant = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { result ->
        result.forEach { (permission, granted) -> access.recordGrant(permission, granted) }
        grantVersion++
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        model.start(intent, savedInstanceState?.getString("revision"), savedInstanceState?.getBoolean("running"))
        shell = WorkspaceWindow(this) { Screen() }
        shell.title(getString(when {
            model.review == null -> R.string.ui_permissions_and_access_history
            model.replace == null -> R.string.ui_import_review
            else -> R.string.ui_replacement_review
        }).trim())
        ManagerWindow.installShell(this, shell)
    }
    override fun onResume() { super.onResume(); grantVersion++ }
    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString("revision", model.revision)
        outState.putBoolean("running", model.running)
    }
    override fun onDestroy() { access.close(); store.close(); super.onDestroy() }

    @Composable private fun Screen() {
        val data = model.page
        val error = model.failure
        val staged = model.review != null
        var selected by rememberSaveable(model.running) { mutableStateOf<String?>(null) }
        var audit by rememberSaveable { mutableIntStateOf(-1) }
        LaunchedEffect(data, model.complete, error) {
            if (data != null) shell.subtitle(data.name)
            if (model.complete) { setResult(RESULT_OK); finish() }
            if (error != null) setResult(REVIEW_FAILED, Intent().putExtra("error", (error as? HostError)?.code ?: "invalid_archive"))
        }
        BackHandler(enabled = model.saving) {}
        Column(Modifier.verticalScroll(rememberScrollState()).padding(12.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            if (error != null) {
                Text(stringResource(R.string.ui_project_check_failed) + error.localizedMessage)
                TextButton(onClick = ::finish) { Text(stringResource(R.string.ui_back_to_projects)) }
                return@Column
            }
            if (data == null || model.saving) {
                Text(stringResource(if (model.saving) R.string.ui_saving_project else R.string.ui_checking_project_and_offline_dependencies))
                return@Column
            }
            if (staged) WorkspaceSection(R.string.studio_archive_content) {
                AccessValue(R.string.studio_request_source, data.source ?: data.name)
                AccessValue(R.string.studio_archive_target, data.target)
                AccessValue(R.string.studio_archive_files, data.files.toString())
                if (model.replace != null) {
                    Text(stringResource(R.string.ui_replace_source_and_dependencies_for) + model.replace + stringResource(R.string.ui_choose_the_desktop_build_separately))
                    Text(stringResource(if (data.additions.isEmpty()) R.string.ui_no_new_capability_sources else R.string.ui_new_capabilities_and_sources))
                    for ((op, owners) in data.additions) Text(op + " · " + owners.joinToString(stringResource(R.string.studio_list_separator)))
                }
            }
            val labels = remember { HostOperations.displayDescriptions(this@ProjectAccessActivity) }
            val grants = remember(data, grantVersion) { data.caps.sources().keys.associateWith { name ->
                try { access.status(name, data.caps) } catch (_: HostError) { null }
            } }
            WorkspaceSection(R.string.studio_access) {
                if (!staged && model.build != null && !intent.getBooleanExtra("formalOnly", false)) Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    for ((running, title) in listOf(false to R.string.studio_access_working, true to R.string.studio_access_running)) {
                        FilterChip(selected = running == model.running, onClick = { model.select(running) }, label = { Text(stringResource(title)) })
                    }
                }
                if (data.caps.sources().isEmpty()) Text(stringResource(R.string.ui_no_host_capabilities_declared_by_the_project))
                data.caps.sources().forEach { (op, owners) ->
                    val status = if (staged) {
                        if (model.replace == null || op in data.additions) R.string.studio_access_new else R.string.studio_access_declared
                    } else grantLabel(grants[op])
                    WorkspaceRow(R.drawable.studio_lock, op, owners.joinToString(stringResource(R.string.studio_list_separator)),
                        { selected = op }, stringResource(status))
                }
            }
            if (staged) Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp, androidx.compose.ui.Alignment.End)) {
                TextButton(onClick = ::finish) { Text(stringResource(R.string.ui_cancel)) }
                Button(onClick = model::publish) { Text(stringResource(if (model.replace == null) R.string.ui_confirm_import else R.string.ui_confirm_replacement)) }
            } else WorkspaceSection(R.string.ui_recent_sensitive_access) {
                if (data.history.isEmpty()) Text(stringResource(R.string.ui_no_records_yet))
                data.history.forEachIndexed { index, row ->
                    WorkspaceRow(R.drawable.studio_clock, row["operation"].toString(), ManagerWindow.timestamp(this@ProjectAccessActivity, (row["timeMs"] as Number).toLong()),
                        { audit = index }, row["outcome"].toString())
                }
            }
            selected?.let { op ->
                val status = grants[op]
                WorkspaceDialog(onDismissRequest = { selected = null }, title = { Text(op) }, text = {
                    Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        AccessValue(R.string.studio_request_source, data.caps.sources()[op].orEmpty().joinToString(stringResource(R.string.studio_list_separator)))
                        AccessValue(R.string.studio_access_interface, labels[op] ?: stringResource(R.string.ui_interface_unavailable_in_this_host_version))
                        AccessValue(R.string.studio_access_permission, status?.get("permission")?.toString() ?: stringResource(R.string.studio_access_none))
                        AccessValue(R.string.studio_access_status, stringResource(grantLabel(status)))
                        Text(stringResource(R.string.access_explanation), style = MaterialTheme.typography.bodySmall)
                        if (grantError.isNotEmpty()) Text(grantError, color = MaterialTheme.colorScheme.error)
                    }
                }, confirmButton = { Close { selected = null; grantError = "" } }, dismissButton = {
                    if (!staged && status?.get("system") in setOf("requestable", "settings_required")) {
                        val settings = status?.get("system") == "settings_required"
                        TextButton(onClick = {
                            try {
                                if (settings) access.settings(op, data.caps)
                                else access.requestablePermission(access.status(op, data.caps))?.let { requestGrant.launch(arrayOf(it)) }
                            } catch (error: RuntimeException) { grantError = error.localizedMessage.orEmpty() }
                        }) { Text(stringResource(if (settings) R.string.ui_open_system_settings else R.string.studio_access_grant)) }
                    }
                })
            }
            data.history.getOrNull(audit)?.let { row ->
                WorkspaceDialog(onDismissRequest = { audit = -1 }, title = { Text(stringResource(R.string.studio_access_audit)) }, text = {
                    Column(verticalArrangement = Arrangement.spacedBy(7.dp)) {
                        AccessValue(R.string.studio_request_operation, row["operation"].toString())
                        Text(ManagerWindow.timestamp(this@ProjectAccessActivity, (row["timeMs"] as Number).toLong()))
                        Text(stringResource(R.string.ui_result).trim(' ', '·') + row["outcome"])
                        Text(stringResource(R.string.ui_audit).trimStart(' ', '·') + row["auditState"])
                        row["requestId"]?.let { AccessValue(R.string.studio_request_id, it.toString()) }
                        row["profile"]?.let { AccessValue(R.string.studio_request_profile, it.toString()) }
                    }
                }, confirmButton = { Close { audit = -1 } })
            }
        }
    }

    private fun grantLabel(status: Map<String, Any?>?) = when (status?.get("system")) {
        "granted" -> R.string.studio_access_granted
        "settings_required" -> R.string.studio_access_settings
        "requestable" -> R.string.studio_access_pending
        "not_required" -> R.string.studio_access_available
        else -> R.string.studio_access_not_provided
    }
}

@Composable private fun AccessValue(label: Int, value: String) {
    Row(Modifier.fillMaxWidth().padding(vertical = 3.dp), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        Text(stringResource(label), Modifier.width(84.dp), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Text(value, style = MaterialTheme.typography.bodyMedium)
    }
}
