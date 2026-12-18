package dev.flutterlauncher.home

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.provider.Settings
import org.json.JSONObject

internal object SystemPalette {
    const val PERMISSION = Manifest.permission.WRITE_SECURE_SETTINGS
    const val REFRESH = "dev.flutterlauncher.home.REFRESH_PALETTE"
    private const val THEME = "theme_customization_overlay_packages"
    private const val PREFIX = "android.theme.customization."

    fun granted(context: Context) = context.checkSelfPermission(PERMISSION) == PackageManager.PERMISSION_GRANTED

    val styles = setOf("TONAL_SPOT", "SPRITZ", "VIBRANT", "EXPRESSIVE", "RAINBOW", "FRUIT_SALAD")

    // Preserve unrelated choices and keep the existing style for color-only callers.
    fun apply(context: Context, primary: Int, style: String?) {
        if (Build.VERSION.SDK_INT < 31 || !granted(context)) return
        runCatching {
            val resolver = context.contentResolver
            val prior = Settings.Secure.getString(resolver, THEME)
            val theme = if (prior.isNullOrBlank()) JSONObject() else JSONObject(prior)
            val color = Integer.toHexString(primary or 0xff000000.toInt())
            val updates = mutableMapOf(
                PREFIX + "system_palette" to color,
                PREFIX + "accent_color" to color,
                PREFIX + "color_source" to "preset",
                PREFIX + "color_index" to "0"
            )
            if (Build.VERSION.SDK_INT >= 33 && style != null && style in styles) {
                updates[PREFIX + "theme_style"] = style
            }
            if (updates.all { (key, value) -> value == theme.optString(key) }) return
            updates.forEach { (key, value) -> theme.put(key, value) }
            theme.put("_applied_timestamp", System.currentTimeMillis())
            Settings.Secure.putString(resolver, THEME, theme.toString())
        }
    }
}
