package dev.flutterlauncher.home

import android.content.ComponentName
import android.content.Context
import android.content.pm.LauncherActivityInfo
import android.os.Process
import android.os.UserHandle
import android.provider.Settings

internal class AppNames(private val context: Context, private val values: ScopedValues, private val configuration: String) {
    private fun scope(user: UserHandle, serial: Long): String {
        if (user == Process.myUserHandle()) return PREFIX + "self"
        val device = Settings.Secure.getString(context.contentResolver, Settings.Secure.ANDROID_ID)
            ?: throw HostError("profile_unavailable", "无法识别工作资料所在设备")
        return PREFIX + WorkspaceFiles.revision("$device/$serial".toByteArray())
    }

    fun read(user: UserHandle, serial: Long, activities: List<LauncherActivityInfo>): Map<String, Any?> {
        val instance = scope(user, serial)
        return buildMap {
            activities.chunked(128).forEach { chunk ->
                val keys = chunk.flatMap { listOf(key(it.componentName), iconKey(it.componentName)) }
                putAll(this@AppNames.values.read(configuration, instance, keys, false).values())
            }
        }
    }

    fun set(user: UserHandle, serial: Long, component: ComponentName, displayName: String, aliases: List<String>, icon: Map<String, Any>?) {
        val label = displayName.trim { it <= ' ' }
        if (label.length > 128 || aliases.size > 16) throw HostError("invalid_argument", "显示名最多 128 个字符，最多可设 16 个别名")
        val names = linkedSetOf<String>()
        for (raw in aliases) {
            val name = raw.trim { it <= ' ' }
            if (name.length > 64) throw HostError("invalid_argument", "每个别名最多 64 个字符")
            if (name.isNotEmpty()) names.add(name)
        }
        val writes = mutableMapOf<String, Any>()
        val deletes = mutableListOf<String>()
        if (label.isEmpty() && names.isEmpty()) deletes.add(key(component))
        else writes[key(component)] = mapOf("displayName" to label, "aliases" to names.toList())
        if (icon != null) {
            IconPacks.Style.from(icon)
            if (icon.isEmpty()) deletes.add(iconKey(component)) else writes[iconKey(component)] = icon
        }
        values.write(configuration, scope(user, serial), null, writes, deletes)
    }

    companion object {
        private const val PREFIX = "launcher.app-names/v1/"
        @JvmStatic fun owns(scope: String?) = scope?.startsWith(PREFIX) == true
        private fun shortKey(component: ComponentName, limit: Int): String {
            val name = component.flattenToShortString()
            return if (name.length <= limit) name else WorkspaceFiles.revision(name.toByteArray())
        }
        @JvmStatic fun key(component: ComponentName) = shortKey(component, 256)
        @JvmStatic fun iconKey(component: ComponentName) = "icon:" + shortKey(component, 251)
    }
}
