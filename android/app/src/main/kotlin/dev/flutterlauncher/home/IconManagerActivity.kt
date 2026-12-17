package dev.flutterlauncher.home

import android.content.Context
import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.core.graphics.drawable.toBitmap
import androidx.lifecycle.ViewModelProvider
import org.json.JSONObject

class IconManagerActivity : ComponentActivity() {
    private val model by lazy { ViewModelProvider(this)[IconEditorState::class.java] }
    lateinit var project: String
        private set
    lateinit var profile: String
        private set
    private lateinit var shell: WorkspaceWindow
    private var changes: StorageEvents? = null
    private val form get() = model.form

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val bound = intent.getStringExtra("profile")
        if (bound == null) {
            val active = ProfileStore(this).use { DesktopDeployment.active(it.readableDatabase) }
            profile = active.profile()
            project = active.project()
        } else {
            profile = bound
            project = intent.getStringExtra("project") ?: return finish()
        }
        model.start(project, profile)
        form.restore(savedInstanceState?.getBundle("editor"))
        shell = WorkspaceWindow(this) { Screen() }
        shell.title(getString(R.string.icons_manager))
        shell.clearActions()
        shell.addBack(::finish)
        shell.action(R.drawable.studio_plus, R.string.icons_add, true) {
            form.edit("", "", IconForm.SAMPLE, "")
            model.notice = ""
        }
        ManagerWindow.installShell(this, shell)
    }
    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putBundle("editor", form.save())
    }
    override fun onResume() {
        super.onResume()
        changes = StorageEvents(this, profile, model::refresh, {}, {})
        model.refresh()
        if (form.dialog in listOf("apps", "transferApps") && model.apps.isEmpty()) model.chooseApps {}
    }
    override fun onPause() { changes?.close(); changes = null; super.onPause() }

    @Composable private fun Screen() {
        val data = model.library
        LaunchedEffect(model.subtitle) { shell.subtitle(model.subtitle) }
        LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            item {
                WorkspaceSection(R.string.studio_icon_custom) {
                    if (data.entries.isEmpty()) Text(stringResource(R.string.studio_icon_none), style = MaterialTheme.typography.bodySmall)
                }
            }
            for ((set, entries) in data.entries.groupBy { it.set }) {
                item(key = "set:$set") { Text(set, Modifier.padding(top = 6.dp), style = MaterialTheme.typography.titleSmall) }
                items(entries, key = { it.set + "/" + it.pkg }) { entry ->
                    val image by produceState<android.graphics.Bitmap?>(null, entry) {
                        try { value = model.thumbnail(entry) }
                        catch (cancel: kotlinx.coroutines.CancellationException) { throw cancel }
                        catch (_: Exception) { value = null }
                    }
                    Surface(onClick = {
                        form.entrySet = entry.set; form.entryPackage = entry.pkg; form.dialog = "options"
                    }, shape = MaterialTheme.shapes.small) {
                        Row(Modifier.fillMaxWidth().padding(8.dp), verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                            Box(Modifier.size(36.dp), contentAlignment = Alignment.Center) {
                                image?.let { Image(it.asImageBitmap(), null, Modifier.fillMaxSize()) } ?: Glyph(R.drawable.studio_grid)
                            }
                            Text(entry.pkg, Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
                            Glyph(R.drawable.studio_chev)
                        }
                    }
                }
            }
            item {
                WorkspaceSection(R.string.icons_sources) {
                    data.sources.filterKeys { it == "system" || it.startsWith("apk:") }.forEach { (id, label) ->
                        Text(label, style = MaterialTheme.typography.bodyMedium)
                        Text(if (id == "system") stringResource(R.string.studio_icon_default) else id.removePrefix("apk:"),
                            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            }
            item {
                WorkspaceSection(R.string.icons_rules) {
                    TextButton(onClick = { form.dialog = "sources" }, enabled = data.sources.keys.any { it != "system" }) {
                        Text(stringResource(R.string.icons_fallback))
                    }
                    data.rules.forEach { (id, dest) -> WorkspaceRow(R.drawable.studio_sliders, model.label(id), model.label(dest), {
                        form.source = id; form.dialog = "clear"
                    }) }
                    if (data.rules.isEmpty()) Text(stringResource(R.string.studio_icon_rules, 0), style = MaterialTheme.typography.bodySmall)
                }
            }
            if (model.notice.isNotBlank() && form.dialog.isEmpty()) item { Text(model.notice, color = MaterialTheme.colorScheme.error) }
        }
        Forms()

    }

    @Composable private fun Forms() {
        val close = { form.dialog = "" }
        val from = mapOf("set" to form.entrySet, "package" to form.entryPackage)
        when (form.dialog) {
            "apps", "transferApps" -> {
                val dest = if (form.dialog == "apps") "edit" else "transfer"
                var query by androidx.compose.runtime.saveable.rememberSaveable { mutableStateOf("") }
                val back = { form.dialog = dest }
                WorkspaceDialog(onDismissRequest = back, title = { Text(stringResource(R.string.icons_choose_app)) },
                    text = {
                        Column {
                            OutlinedTextField(query, { query = it }, Modifier.fillMaxWidth(), singleLine = true,
                                label = { Text(stringResource(R.string.icon_app_filter)) })
                            val matches = remember(query, model.apps) { model.apps.keys.filter { it.contains(query.trim(), ignoreCase = true) } }
                            LazyColumn(Modifier.heightIn(max = 320.dp)) {
                                if (matches.isEmpty()) item { Text(stringResource(R.string.workspace_no_matches)) }
                                items(matches, key = { it }) { label ->
                                    Option(label) { form.pkg = model.apps.getValue(label); back() }
                                }
                            }
                        }
                    }, confirmButton = { Option(stringResource(R.string.ui_back), back) })

            }
            "sources", "targets" -> {
                val chooseSource = form.dialog == "sources"
                val title = if (chooseSource) stringResource(R.string.icons_sources) else stringResource(R.string.icons_backup_for, model.label(form.source))
                Menu(title, { if (chooseSource) close() else form.dialog = "sources" }) {
                    val eligible = model.library.sources.keys.filter { if (chooseSource) it != "system" else it != form.source }
                    if (eligible.isEmpty()) Text(stringResource(R.string.ui_no_records_yet))
                    eligible.forEach { id -> Option(model.label(id)) {
                        if (chooseSource) { form.source = id; form.dialog = "targets" }
                        else model.change("setFallback", mapOf("source" to form.source, "fallback" to id), close)
                    } }
                }
            }
            "options" -> Menu(form.entryPackage, close) {
                Option(stringResource(R.string.icons_modify)) {
                    model.read(IconEntry(form.entrySet, form.entryPackage)) { form.edit(it.entry.set, it.entry.pkg, it.json, it.revision) }
                }
                for ((op, label) in listOf("copy" to R.string.ui_copy, "move" to R.string.icons_move)) {
                    Option(stringResource(label)) { form.op = op; form.set = form.entrySet; form.pkg = form.entryPackage; form.dialog = "transfer" }
                }
                Option(stringResource(R.string.ui_delete)) { form.dialog = "delete" }
            }
            "delete", "clear" -> {
                val delete = form.dialog == "delete"
                val title = if (delete) R.string.ui_delete else R.string.icons_clear
                FormDialog(stringResource(title), close, title, {
                    if (delete) model.change("remove", from, close)
                    else model.change("setFallback", mapOf("source" to form.source, "fallback" to ""), close)
                }) { Text(if (delete) form.entryPackage else model.label(form.source)) }
            }
            "transfer" -> FormDialog(stringResource(if (form.op == "copy") R.string.ui_copy else R.string.icons_move), close, R.string.ui_save, {
                model.change(form.op, from + mapOf("toSet" to form.set.trim(), "toPackage" to form.pkg.trim()), close)
            }) { Fields(false); Option(stringResource(R.string.icons_choose_app)) { model.chooseApps { form.dialog = "transferApps" } } }
            "edit", "preview" -> {
                val bitmap = remember(form.json) {
                    runCatching { VectorArtwork.parse(artwork()).toBitmap(108, 108).asImageBitmap() }
                }
                FormDialog(stringResource(if (form.revision.isEmpty()) R.string.icons_add else R.string.icons_modify),
                    close, R.string.ui_save, {
                        model.change("put", mapOf("set" to form.set.trim(), "package" to form.pkg.trim(),
                            "expectedRevision" to form.revision, "artwork" to artwork()), close)
                    }, valid = bitmap.isSuccess && form.pkg.isNotBlank() && form.set.isNotBlank()) {
                    Fields(form.revision.isNotEmpty())
                    if (form.revision.isEmpty()) Option(stringResource(R.string.icons_choose_app)) { model.chooseApps { form.dialog = "apps" } }
                    bitmap.getOrNull()?.let { Image(it, stringResource(R.string.icons_preview), Modifier.size(64.dp)) }
                    OutlinedTextField(form.json, { form.json = it }, Modifier.fillMaxWidth(), label = { Text(stringResource(R.string.icons_art)) },
                        textStyle = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace), minLines = 3, maxLines = 8,
                        isError = bitmap.isFailure, supportingText = { Text(bitmap.exceptionOrNull()?.localizedMessage ?: stringResource(R.string.icons_tip)) })
                }
            }
        }
    }

    private fun artwork(): Map<*, *> {
        require(form.json.length <= 65536) { getString(R.string.icons_art) }
        return HostOperations.value(JSONObject(form.json)) as Map<*, *>
    }
    @Composable private fun Fields(locked: Boolean) {
        var expanded by remember { mutableStateOf(false) }
        Box {
            OutlinedTextField(form.set, { form.set = it }, Modifier.fillMaxWidth(), singleLine = true, enabled = !locked,
                label = { Text(stringResource(R.string.icons_set)) }, trailingIcon = {
                    if (!locked) IconButton(onClick = { expanded = true }) { Glyph(R.drawable.studio_chev) }
                })
            DropdownMenu(expanded, { expanded = false }) {
                model.library.sources.keys.filter { it.startsWith("set:") }.forEach { id ->
                    DropdownMenuItem({ Text(model.label(id)) }, { form.set = id.removePrefix("set:"); expanded = false })
                }
            }
        }
        OutlinedTextField(form.pkg, { form.pkg = it }, Modifier.fillMaxWidth(), enabled = !locked, singleLine = true, label = { Text(stringResource(R.string.icons_package)) })
    }
    @Composable private fun Option(label: String, act: () -> Unit) {
        TextButton(onClick = act, enabled = !model.busy) { Text(label) }
    }
    @Composable private fun Menu(title: String, cancel: () -> Unit, content: @Composable ColumnScope.() -> Unit) =
        FormDialog(title, cancel, null, {}, content = content)

    @Composable private fun FormDialog(title: String, cancel: () -> Unit, acceptLabel: Int?, accept: () -> Unit,
                                        cancelLabel: Int = R.string.ui_cancel, valid: Boolean = true, content: @Composable ColumnScope.() -> Unit) {
        WorkspaceDialog(onDismissRequest = { if (!model.busy) cancel() }, title = { Text(title) },
            text = { Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                content()
                if (model.notice.isNotBlank()) Text(model.notice, color = MaterialTheme.colorScheme.error)
            } },
            confirmButton = { if (acceptLabel != null) Button(onClick = accept, enabled = valid && !model.busy) { Text(stringResource(acceptLabel)) } },
            dismissButton = { Option(stringResource(cancelLabel), cancel) })
    }
    companion object {
        @JvmStatic fun intent(context: Context, project: String, profile: String) = Intent(context, IconManagerActivity::class.java)
            .putExtra("project", project).putExtra("profile", profile)
    }
}
