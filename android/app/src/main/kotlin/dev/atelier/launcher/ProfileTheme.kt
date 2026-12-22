package dev.atelier.launcher

import android.content.Context

internal data class ProfileTheme(val mode: String = "system", val seed: Int? = null, val style: String = "TONAL_SPOT") {
    companion object {
        val modes = linkedMapOf("system" to "跟随系统", "light" to "浅色", "dark" to "深色")
        val colors = linkedMapOf("auto" to "跟随壁纸", "A45066" to "蔷薇", "436899" to "靛蓝",
            "296C63" to "松绿", "80571D" to "琥珀", "705392" to "紫藤", "505F68" to "石墨")
        fun read(store: ProfileStore, owner: String = store.active()): ProfileTheme {
            val data = store.values().read(owner, CommonProfiles.THEME, null, true).values()
            return ProfileTheme(data["mode"] as? String ?: "system",
                (data["seed"] as? String)?.toIntOrNull(16)?.or(0xff000000.toInt()),data["style"] as? String ?: "TONAL_SPOT")
        }
        fun current(context: Context) = ProfileStore(context).use { read(it) }
        fun apply(context: Context) {
            val prefs = current(context)
            if (prefs.seed != null) SystemPalette.apply(context,prefs.seed,prefs.style)
            else context.sendBroadcast(android.content.Intent(SystemPalette.REFRESH).setPackage(context.packageName))
        }
    }
}
