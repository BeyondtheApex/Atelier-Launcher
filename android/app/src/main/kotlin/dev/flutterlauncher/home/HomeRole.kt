package dev.flutterlauncher.home

import android.app.Activity
import android.app.role.RoleManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.provider.Settings
import io.flutter.plugin.common.MethodChannel

internal class HomeRole {
    private var pending: MethodChannel.Result? = null

    fun request(activity: Activity, resumed: Boolean, result: MethodChannel.Result) {
        if (pending != null) throw HostError("busy", "正在选择默认桌面")
        val state = status(activity)
        if (state["held"] == true) {
            result.success(state)
            return
        }
        if (state["available"] != true) throw HostError("unavailable", "系统没有桌面选择入口")
        if (!resumed) throw HostError("foreground_required", "请在前台选择默认桌面")
        pending = result
        try {
            choose(activity, REQUEST)
        } catch (error: RuntimeException) {
            pending = null
            throw error
        }
    }

    fun result(activity: Activity, code: Int) {
        if (code != REQUEST) return
        val reply = pending ?: return
        pending = null
        reply.success(status(activity))
    }

    fun close() {
        SystemEffects.windowClosed(pending)
        pending = null
    }

    companion object {
        private const val REQUEST = 7713

        @JvmStatic fun held(context: Context): Boolean {
            if (Build.VERSION.SDK_INT >= 29)
                return context.getSystemService(RoleManager::class.java)?.isRoleHeld(RoleManager.ROLE_HOME) == true
            val home = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)
            return context.packageManager.resolveActivity(home, PackageManager.MATCH_DEFAULT_ONLY)
                ?.activityInfo?.packageName == context.packageName
        }

        @JvmStatic fun status(context: Context): Map<String, Boolean> {
            val available = if (Build.VERSION.SDK_INT >= 29)
                context.getSystemService(RoleManager::class.java)?.isRoleAvailable(RoleManager.ROLE_HOME) == true
            else Intent(Settings.ACTION_HOME_SETTINGS).resolveActivity(context.packageManager) != null
            return mapOf("available" to available, "held" to held(context))
        }

        @JvmStatic fun choose(activity: Activity, request: Int) {
            var choice = Intent(Settings.ACTION_HOME_SETTINGS)
            if (Build.VERSION.SDK_INT >= 29) {
                val roles = activity.getSystemService(RoleManager::class.java)
                if (roles?.isRoleAvailable(RoleManager.ROLE_HOME) == true && !roles.isRoleHeld(RoleManager.ROLE_HOME))
                    choice = roles.createRequestRoleIntent(RoleManager.ROLE_HOME)
            }
            activity.startActivityForResult(choice, request)
        }
    }
}
