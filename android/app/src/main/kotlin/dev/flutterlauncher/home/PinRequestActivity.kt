package dev.flutterlauncher.home

import android.app.Activity
import android.content.pm.LauncherApps
import android.content.pm.LauncherApps.PinItemRequest
import android.os.Bundle
import android.widget.Toast

class PinRequestActivity : Activity() {
    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        try {
            if (!HomeRole.held(this)) return
            val type = when (intent.action) {
                LauncherApps.ACTION_CONFIRM_PIN_APPWIDGET -> PinItemRequest.REQUEST_TYPE_APPWIDGET
                LauncherApps.ACTION_CONFIRM_PIN_SHORTCUT -> PinItemRequest.REQUEST_TYPE_SHORTCUT
                else -> return
            }
            val request = getSystemService(LauncherApps::class.java)?.getPinItemRequest(intent) ?: return
            if (request.requestType != type || !request.isValid) return
            pending = request
            startActivity(HomeActivity.homeIntent(this))
        } catch (_: RuntimeException) {
            pending = null
            Toast.makeText(this, R.string.ui_could_not_open_pin_request, Toast.LENGTH_SHORT).show()
        } finally {
            finish()
        }
    }

    companion object {
        // Both activities consume system requests on the desktop process's main thread.
        private var pending: PinItemRequest? = null
        @JvmStatic fun take(): PinItemRequest? = pending.also { pending = null }
    }
}
