package dev.flutterlauncher.home

import android.content.ActivityNotFoundException
import android.content.ComponentName
import android.content.pm.LauncherApps
import android.content.pm.ShortcutInfo
import android.os.UserHandle

internal class AppShortcuts(private val launcher: LauncherApps) {
    private fun query(component: ComponentName, user: UserHandle, id: String?): List<ShortcutInfo> {
        if (!launcher.hasShortcutHostPermission()) throw HostError("home_role_required", "请先将 Launcher 设为系统默认桌面")
        val query = LauncherApps.ShortcutQuery().setPackage(component.packageName).setActivity(component)
            .setQueryFlags(LauncherApps.ShortcutQuery.FLAG_MATCH_MANIFEST or LauncherApps.ShortcutQuery.FLAG_MATCH_DYNAMIC or
                LauncherApps.ShortcutQuery.FLAG_MATCH_PINNED)
        if (id != null) query.setShortcutIds(listOf(id))
        return try { launcher.getShortcuts(query, user).orEmpty() }
        catch (_: SecurityException) { throw HostError("shortcut_access_denied", "系统已限制此资料的快捷方式访问") }
        catch (_: IllegalStateException) { throw HostError("app_unavailable", "Android 用户资料尚未解锁") }
    }

    fun list(component: ComponentName, user: UserHandle): List<Map<String, Any>> =
        query(component, user, null).sortedWith(compareBy({ !it.isDeclaredInManifest }, { it.rank }, { it.id })).map { item ->
            buildMap {
                put("id", item.id)
                put("label", item.shortLabel?.toString() ?: item.id)
                put("rank", item.rank)
                put("manifest", item.isDeclaredInManifest)
                put("dynamic", item.isDynamic)
                put("pinned", item.isPinned)
                put("enabled", item.isEnabled)
                item.disabledMessage?.let { put("disabledMessage", it.toString()) }
            }
        }

    fun launch(component: ComponentName, user: UserHandle, id: String) {
        if (id.isEmpty()) throw HostError("invalid_argument", "缺少快捷方式 ID")
        val item = query(component, user, id).firstOrNull() ?: throw HostError("shortcut_unavailable", "应用已移除该快捷方式")
        if (!item.isEnabled) throw HostError("shortcut_disabled", item.disabledMessage?.toString() ?: "应用已停用该快捷方式")
        try { launcher.startShortcut(item, null, null) }
        catch (_: ActivityNotFoundException) { throw HostError("shortcut_unavailable", "系统无法打开该快捷方式") }
        catch (_: IllegalStateException) { throw HostError("shortcut_unavailable", "系统无法打开该快捷方式") }
        catch (_: SecurityException) { throw HostError("shortcut_access_denied", "系统已限制此快捷方式的启动") }
    }
}
