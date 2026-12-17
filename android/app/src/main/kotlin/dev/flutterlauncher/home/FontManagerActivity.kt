package dev.flutterlauncher.home

import android.app.Application
import android.net.Uri
import android.os.Bundle
import android.text.format.Formatter
import androidx.activity.ComponentActivity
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
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal data class FontEntry(val id: String, val label: String, val bytes: Long)
internal data class FontState(val fonts: List<FontEntry> = emptyList(), val notice: String = "")

internal class FontModel(private val app: Application) : AndroidViewModel(app) {
    private val library = FontLibrary(app)
    private val lock = Mutex()
    val state = MutableStateFlow(FontState())

    init { update { library.clearInterruptedImports() } }
    fun import(uri: Uri) = update { library.importFile(uri) }
    fun remove(id: String) = update { library.remove(id) }

    private fun update(action: () -> Unit) {
        viewModelScope.launch {
            lock.withLock {
                state.value = withContext(Dispatchers.IO) {
                    var notice = ""
                    try { action() } catch (e: CancellationException) { throw e } catch (e: Exception) {
                        notice = app.getString(R.string.ui_operation_failed) + e.localizedMessage
                    }
                    try {
                        val rows = library.list().map { FontEntry(it["id"] as String, it["label"] as String, (it["bytes"] as? Number)?.toLong() ?: 0L) }
                        FontState(rows, notice)
                    } catch (e: CancellationException) { throw e } catch (e: Exception) {
                        state.value.copy(notice = app.getString(R.string.ui_operation_failed) + e.localizedMessage)
                    }
                }
            }
        }
    }
}

class FontManagerActivity : ComponentActivity() {
    private val model by lazy { ViewModelProvider(this)[FontModel::class.java] }
    private val picker = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri -> uri?.let(model::import) }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val shell = WorkspaceWindow(this) {
            val state by model.state.collectAsState()
            var selected by rememberSaveable { mutableStateOf<String?>(null) }
            Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(12.dp)) {
                if (state.notice.isNotEmpty()) Text(state.notice)
                WorkspaceSection(R.string.workspace_font_library) {
                    state.fonts.forEach { font ->
                        if (font.id == FontLibrary.SYSTEM) WorkspaceRow(R.drawable.studio_type, font.label, stringResource(R.string.studio_system_typeface), { selected = font.id })
                        else WorkspaceRow(R.drawable.studio_type, font.label, "", { selected = font.id }, Formatter.formatFileSize(this@FontManagerActivity, font.bytes))
                    }
                }
            }
            state.fonts.firstOrNull { it.id == selected }?.let { font ->
                if (font.id == FontLibrary.SYSTEM) WorkspaceDialog(onDismissRequest = { selected = null },
                    title = { Text(font.label) }, text = { Text(stringResource(R.string.studio_system_typeface_info)) },
                    confirmButton = { Close { selected = null } })
                else WorkspaceDialog(onDismissRequest = { selected = null }, title = { Text(font.label) },
                    text = { Text(stringResource(R.string.font_remove_message)) },
                    confirmButton = { TextButton(onClick = { selected = null; model.remove(font.id) }) { Text(stringResource(R.string.ui_delete)) } },
                    dismissButton = { Close { selected = null } })
            }
        }
        shell.subtitle(R.string.studio_device_fonts)
        shell.action(R.drawable.studio_plus, R.string.font_import, true) { picker.launch(arrayOf("*/*")) }
        ManagerWindow.installShell(this, shell)
    }
}
