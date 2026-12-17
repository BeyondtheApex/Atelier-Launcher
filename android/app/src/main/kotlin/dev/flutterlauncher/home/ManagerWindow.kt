package dev.flutterlauncher.home

import android.app.Activity
import android.content.Context
import android.graphics.Color
import android.os.Build
import android.text.format.DateFormat
import androidx.core.view.WindowCompat
import java.util.Date

internal object ManagerWindow {
    @Suppress("DEPRECATION")
    fun installShell(activity: Activity, shell: WorkspaceWindow) {
        val window = activity.window
        WindowCompat.setDecorFitsSystemWindows(window, false)
        window.statusBarColor = Color.TRANSPARENT
        window.navigationBarColor = Color.TRANSPARENT
        if (Build.VERSION.SDK_INT >= 29) {
            window.isStatusBarContrastEnforced = false
            window.isNavigationBarContrastEnforced = true
        }
        val lightBars = activity.resources.getBoolean(R.bool.studio_light_bars)
        WindowCompat.getInsetsController(window, window.decorView).apply {
            isAppearanceLightStatusBars = lightBars
            isAppearanceLightNavigationBars = lightBars
        }
        activity.setContentView(shell)
    }

    fun timestamp(context: Context, millis: Long): String {
        val instant = Date(millis)
        return DateFormat.getDateFormat(context).format(instant) + " " + DateFormat.getTimeFormat(context).format(instant)
    }
}
