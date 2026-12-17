package dev.flutterlauncher.home

import android.content.pm.LauncherApps.PinItemRequest
import android.os.Bundle
import io.flutter.plugin.common.MethodChannel

/** Only the receipt ID crosses Activity recreation. The old Flutter channel belongs to the old window. */
@JvmRecord
internal data class WidgetRequest(
    val key: String,
    val widgetId: Int,
    val initial: Boolean,
    val stage: Int,
    val result: MethodChannel.Result?,
    val pin: PinItemRequest?
) {
    fun configure(requestCode: Int) = copy(stage = requestCode)

    fun save(profile: String) = Bundle().apply {
        putString("profile", profile)
        putString("key", key)
        putInt("widget", widgetId)
        putBoolean("initial", initial)
        putInt("stage", stage)
        putParcelable("pin", pin)
        (result as? SystemEffects.Receipt)?.let { putString("request", it.requestId()) }
    }

    companion object {
        @Suppress("DEPRECATION")
        @JvmStatic fun restore(state: Bundle?, profile: String, placements: WidgetPlacements, gateway: ShellGateway): WidgetRequest? {
            if (state == null || state.getString("profile") != profile) return null
            val key = state.getString("key") ?: return null
            val id = state.getInt("widget")
            if (id <= 0) return null
            val initial = state.getBoolean("initial")
            try {
                val item = placements.get(key)
                if (id != item.widgetId || initial != item.state.startsWith("binding")) return null
            } catch (removed: HostError) {
                if (removed.code == "invalid_scope") return null
                throw removed
            }
            val operation = if (initial) "widgets.bind" else "widgets.configure"
            return WidgetRequest(key, id, initial, state.getInt("stage"),
                gateway.restoreWindowResult(state.getString("request"), operation), state.getParcelable("pin"))
        }
    }
}
