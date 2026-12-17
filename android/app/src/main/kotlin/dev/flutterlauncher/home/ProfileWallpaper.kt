package dev.flutterlauncher.home

import android.app.WallpaperColors
import android.app.WallpaperManager
import android.content.Context
import android.os.Build
import androidx.annotation.RequiresApi
import java.io.IOException

internal class ProfileWallpaper(context: Context, store: ProfileStore, private val profile: String) {
    private val values = store.values()
    private val system = context.getSystemService(WallpaperManager::class.java)
    @JvmField val renderer = WallpaperRenderer(context)

    private fun snapshot() = values.read(profile, "", WallpaperLayout.KEYS, true)
    fun read() = WallpaperLayout.read(snapshot().values())
    fun state() = read().result(renderer.assets)

    fun save(original: WallpaperLayout, edit: WallpaperLayout) {
        if (edit.mode() == "photo" && renderer.assets.resolve(edit.asset()) == null)
            throw HostError("asset_missing", "请先选择可读取的壁纸图片")
        repeat(4) { attempt ->
            val current = snapshot()
            if (original != WallpaperLayout.read(current.values()))
                throw HostError("revision_conflict", "壁纸已在另一处修改，请重新打开")
            if (original == edit) return
            try {
                values.write(profile, "", current.revision(), edit.settings(), emptyList())
                return
            } catch (changed: HostError) {
                if (changed.code != "revision_conflict" || attempt == 3) throw changed
            }
        }
    }

    @Throws(IOException::class)
    fun colors(): Map<String, Any> {
        val layout = read()
        val palette = if (layout.mode() == "system") {
            if (Build.VERSION.SDK_INT >= 27 && system?.isWallpaperSupported == true)
                palette(system.getWallpaperColors(WallpaperManager.FLAG_SYSTEM))
            else emptyList()
        } else {
            val sample = renderer.render(layout, renderer.display(128))
            try {
                if (Build.VERSION.SDK_INT >= 27) palette(WallpaperColors.fromBitmap(sample))
                else listOf(Integer.toUnsignedLong(sample.getPixel(sample.width / 2, sample.height / 2)))
            } finally { sample.recycle() }
        }
        return mapOf("mode" to layout.mode(), "argb" to palette)
    }

    @RequiresApi(27)
    private fun palette(colors: WallpaperColors?) = colors?.let {
        listOfNotNull(it.primaryColor, it.secondaryColor, it.tertiaryColor).map { color -> Integer.toUnsignedLong(color.toArgb()) }
    }.orEmpty()

    fun checkSystem() {
        if (system?.isWallpaperSupported != true) throw HostError("unsupported", "设备不支持设置壁纸")
        if (!system.isSetWallpaperAllowed) throw HostError("policy_denied", "设备策略禁止设置壁纸")
    }

    @Throws(IOException::class)
    fun publish(layout: WallpaperLayout, target: String): Map<String, Any> {
        checkSystem()
        val manager = requireNotNull(system)
        val flags = when (target) {
            "home" -> WallpaperManager.FLAG_SYSTEM
            "lock" -> WallpaperManager.FLAG_LOCK
            "both" -> WallpaperManager.FLAG_SYSTEM or WallpaperManager.FLAG_LOCK
            else -> throw HostError("invalid_argument", "系统壁纸目标无效")
        }
        if (layout != read()) throw HostError("revision_conflict", "待发布的壁纸已变化")
        val bitmap = renderer.render(layout, renderer.display(3072))
        val id = try { manager.setBitmap(bitmap, null, false, flags) } finally { bitmap.recycle() }
        if (id <= 0) throw HostError("publish_failed", "系统未确认壁纸发布")
        val home = manager.getWallpaperId(WallpaperManager.FLAG_SYSTEM)
        val lock = manager.getWallpaperId(WallpaperManager.FLAG_LOCK)
        return mapOf("target" to target, "id" to id, "homeId" to home, "lockId" to lock,
            "homeApplied" to (home == id), "lockApplied" to (lock == id || lock < 0 && home == id))
    }
}
