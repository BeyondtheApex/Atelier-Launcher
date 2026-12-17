package dev.flutterlauncher.home

import android.app.Activity
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.lifecycle.lifecycleScope
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.res.stringResource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

open class AotToolsActivity : PreviewToolsHost() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val owner = AotPreviewActivity.current
        if (owner == null || owner.session != intent.getStringExtra("session")) { finish(); return }
        val queries = owner.queries ?: run { finish(); return }
        if (showAgent(owner)) return
        setContent { WorkspaceTheme { PreviewToolsMenu(this, queries) } }
    }

}

class SecondAotToolsActivity : AotToolsActivity()

@Composable
internal fun PreviewSessionActions(tools: ComponentActivity, root: Activity, origin: Bundle, confirm: (Int) -> Unit) {
    val project = requireNotNull(root.intent.getStringExtra(AotPreviewActivity.PROJECT))
    val draft = requireNotNull(root.intent.getStringExtra("draft"))
    PreviewToolButton(R.string.studio_edit_preview_profile) {
        tools.startActivity(WallpaperActivity.intent(tools, project, draft, "settings").putExtra(WallpaperFrame.ORIGIN, origin))
    }
    PreviewToolButton(R.string.ui_apply_preview_settings) { confirm(R.string.ui_apply_preview_settings) }
    PreviewToolButton(R.string.ui_end_preview) { confirm(R.string.ui_end_preview) }
}

@Composable
internal fun PreviewSessionConfirmation(tools: ComponentActivity, root: Activity, action: Int, back: () -> Unit) {
    val end = action == R.string.ui_end_preview
    var saving by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    val close = { if (!saving) back() }
    CompositionLocalProvider(LocalManagementDialogs provides true) {
        WorkspaceDialog(onDismissRequest = close,
            title = { Text(if (end) stringResource(R.string.layer_finish, stringResource(requireNotNull(root.intent.getStringExtra(PreviewLayers.ROLE)).layerTitle())) else stringResource(action)) },
            text = { Text(error ?: stringResource(if (end) R.string.studio_preview_end_note
                else R.string.ui_save_preview_settings_and_layout_to_this)) },
            dismissButton = { TextButton(onClick = close, enabled = !saving) { Text(stringResource(R.string.ui_cancel)) } },
            confirmButton = {
                TextButton(enabled = !saving, onClick = {
                    if (end) {
                        val session = if (root is AotPreviewActivity) root.session else JitPreparationActivity.session?.sessionId
                        if (session != null) PreviewLayers.command(tools, "end", PreviewLayers.info(root,session).apply { putBoolean("focus", true) })
                        tools.finish()
                        root.finishAndRemoveTask()
                    } else {
                        saving = true
                        tools.lifecycleScope.launch {
                            try {
                                withContext(Dispatchers.IO) {
                                    val project = requireNotNull(root.intent.getStringExtra(AotPreviewActivity.PROJECT))
                                    val draft = requireNotNull(root.intent.getStringExtra("draft"))
                                    val context = tools.applicationContext
                                    ProfileStore(context).use { PreviewProfiles.apply(context, it, draft, ShellProjects(context).get(project)) }
                                }
                                android.widget.Toast.makeText(tools, R.string.ui_profile_saved, android.widget.Toast.LENGTH_SHORT).show()
                                back()
                            } catch (cancel: CancellationException) {
                                throw cancel
                            } catch (failure: Exception) {
                                error = failure.localizedMessage ?: tools.getString(R.string.ui_could_not_save_preview_settings)
                            } finally {
                                saving = false
                            }
                        }
                    }
                }) {
                    Text(stringResource(if (end) R.string.ui_end_preview else R.string.ui_save))
                }
            })
    }
}
