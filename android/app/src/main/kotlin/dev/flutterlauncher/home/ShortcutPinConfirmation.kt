package dev.flutterlauncher.home

import android.app.Activity
import android.content.pm.LauncherApps
import android.database.DatabaseUtils
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import androidx.activity.ComponentDialog
import androidx.compose.ui.platform.ComposeView
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import java.util.concurrent.Executor
import java.util.function.BiConsumer
import java.util.function.Consumer

/** Multiple callers observe the one decision for the currently displayed framework request. */
internal class ShortcutPinConfirmation(
    private val activity: Activity, private val store: ProfileStore, private val profile: String,
    private val placements: PinnedShortcuts, private val worker: Executor
) {
    private data class Observer(val success: Consumer<String>, val failure: BiConsumer<String, String?>)
    private var request: LauncherApps.PinItemRequest? = null
    private var dialog: ComponentDialog? = null
    private val observers = mutableListOf<Observer>()

    fun receive(next: LauncherApps.PinItemRequest) {
        close()
        request = next
    }

    fun show(success: Consumer<String>, failure: BiConsumer<String, String?>) {
        val current = request?.takeIf { it.isValid } ?: throw HostError("no_request", activity.getString(R.string.ui_no_pending_shortcut_request))
        if (dialog == null) {
            val info = requireNotNull(current.shortcutInfo)
            val name = DatabaseUtils.stringForQuery(store.readableDatabase, "SELECT name FROM profiles WHERE id=?", arrayOf(profile))
            val confirmation = ComponentDialog(activity)
            confirmation.window?.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            val content = ComposeView(confirmation.context)
            content.setContent {
                WorkspaceTheme {
                    Surface(shape = MaterialTheme.shapes.extraLarge, modifier = Modifier.widthIn(max = 440.dp)) {
                        Column(Modifier.padding(24.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
                            Text(stringResource(R.string.ui_pin_app_shortcut), style = MaterialTheme.typography.titleLarge)
                            Text(info.`package` + "\n" + stringResource(R.string.pin_prompt, info.shortLabel?.toString().orEmpty(), name))
                            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                                TextButton(onClick = ::close) { Text(stringResource(R.string.ui_cancel)) }
                                Button(onClick = { accept(current) }) { Text(stringResource(R.string.ui_add_shortcut)) }
                            }
                        }
                    }
                }
            }
            confirmation.setContentView(content)
            confirmation.setOnDismissListener { if (dialog === confirmation) close() }
            dialog = confirmation
            confirmation.show()
        }
        observers += Observer(success, failure)
    }

    private fun accept(expected: LauncherApps.PinItemRequest) {
        if (request !== expected) return
        val listeners = detach()
        worker.execute {
            try {
                val handle = placements.accept(expected)
                activity.runOnUiThread { listeners.forEach { it.success.accept(handle) } }
            } catch (error: RuntimeException) {
                val code = (error as? HostError)?.code ?: "unavailable"
                activity.runOnUiThread { listeners.forEach { it.failure.accept(code, error.localizedMessage) } }
            }
        }
    }

    private fun detach(): List<Observer> {
        val listeners = observers.toList()
        observers.clear()
        request = null
        val shown = dialog
        dialog = null
        shown?.dismiss()
        return listeners
    }

    fun close() {
        val message = activity.getString(R.string.ui_shortcut_pinning_cancelled)
        detach().forEach { it.failure.accept("cancelled", message) }
    }
}
