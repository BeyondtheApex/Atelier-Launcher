package dev.atelier.launcher

import android.content.Context
import android.util.Log
import io.flutter.plugin.common.MethodCall
import java.io.IOException

internal class StorageCalls(context: Context, store: ProfileStore, private val profile: String) {
    private val values = store.values()
    @JvmField val wallpaper = ProfileWallpaper(context, store, profile)

    fun handle(call: MethodCall): Any? {
        val scope = instance(call)
        return when (call.method) {
            "wallpaper.get", "wallpaper.watch" -> wallpaper.state()
            "wallpaper.setMode", "wallpaper.setLocal" -> {
                val original = wallpaper.read()
                val next = if (call.method == "wallpaper.setMode") original.mode(requireNotNull(call.argument("mode")))
                else adjustPhoto(call, original)
                wallpaper.save(original, next)
                next.result(wallpaper.renderer.assets)
            }
            else -> scoped(call, scope, profile, values) { changes ->
                if (scope.isEmpty() && changes.containsKey("wallpaperAsset") &&
                    wallpaper.read().asset() != changes["wallpaperAsset"])
                    throw HostError("invalid_argument", "请通过图片选择器为当前配置导入壁纸")
            }
        }
    }

    class Configuration(private val reply: MutableMap<String, Any?>, private val settings: MutableMap<String, Any?>,
                        private val photo: WallpaperLayout?) {
        fun reply() = reply
        fun photo() = photo
        fun render(renderer: WallpaperRenderer): Map<String, Any?> {
            try {
                photo?.let { settings["wallpaperPath"] = renderer.cachedPhoto(it).absolutePath }
            } catch (error: IOException) {
                Log.w("LauncherWallpaper", "Using gradient for unreadable wallpaper", error)
            } catch (error: RuntimeException) {
                Log.w("LauncherWallpaper", "Using gradient for unreadable wallpaper", error)
            }
            return reply
        }
    }

    fun configuration(call: MethodCall): Configuration {
        val scope = instance(call)
        val snapshot = values.read(profile, scope, null, true)
        val settings = snapshot.values()
        val photo = if (scope.isEmpty()) {
            val layout = wallpaper.read()
            settings.putAll(layout.settings())
            if ("wallpaperMode" in settings) settings["wallpaperMode"] = layout.mode()
            settings.remove("wallpaperPath")
            layout.takeIf { call.argument<Boolean>("includeWallpaperPath") != false && it.mode() == "photo" }
        } else null
        val reply = if (call.argument<Boolean>("includeRevision") == true)
            snapshot.result().apply { put("profile", profile) } else settings
        return Configuration(reply, settings, photo)
    }

    companion object {
        @JvmStatic fun instance(call: MethodCall): String {
            val scope = ScopedValues.instance(call.argument("instance"))
            if (scope == CommonProfiles.PAPER || AppNames.owns(scope)) throw HostError("invalid_scope", "请使用专用设置接口")
            if (IconSets.owns(scope)) throw HostError("invalid_scope", "请使用图标集接口访问此数据")
            if (PinnedShortcuts.SCOPE == scope) throw HostError("invalid_scope", "请使用固定快捷方式接口访问此数据")
            return scope
        }

        fun scoped(call: MethodCall, scope: String, profile: String, values: ScopedValues,
                   checkAssets: (Map<*, *>) -> Unit): Any? {
            val expected = call.argument<Number>("expectedRevision")
            val keys = call.argument<List<String>>("keys")
            return when (call.method) {
                "config.set" -> {
                    val updates = mapOf(call.argument<String>("key") to call.argument<String>("value"))
                    checkAssets(updates)
                    values.write(profile, scope, expected, updates, emptyList())
                    null
                }
                "storage.writeBatch" -> {
                    val updates = requireNotNull(call.argument<Map<*, *>>("values"))
                    checkAssets(updates)
                    values.write(profile, scope, expected, updates, call.argument<List<String>>("deleteKeys").orEmpty())
                }
                "storage.delete" -> values.write(profile, scope, expected, emptyMap<String, Any?>(), requireNotNull(keys))
                "storage.read" -> values.read(profile, scope, keys, false).result()
                "storage.watch", "config.watch" -> {
                    val strings = call.method == "config.watch"
                    val after = call.argument<Number>("afterRevision")?.toLong()
                    if (after != null && after == values.read(profile, scope, emptyList(), strings).revision())
                        mapOf("revision" to after)
                    else values.read(profile, scope, keys, strings).result()
                }
                else -> throw HostError("unsupported", "当前宿主不支持 " + call.method)
            }
        }

        fun adjustPhoto(call: MethodCall, original: WallpaperLayout): WallpaperLayout {
            val asset = original.asset() ?: throw HostError("asset_missing", "请先导入本地图")
            return WallpaperLayout("photo", asset, adjust(call, "centerX", original.x(), 0.0, 1.0),
                adjust(call, "centerY", original.y(), 0.0, 1.0), adjust(call, "zoom", original.zoom(), 1.0, 8.0),
                adjust(call, "shade", original.shade(), 0.0, 1.0))
        }

        private fun adjust(call: MethodCall, key: String, fallback: Double, min: Double, max: Double): Double {
            val value = call.argument<Number>(key)?.toDouble() ?: return fallback
            if (!value.isFinite() || value !in min..max) throw HostError("invalid_argument", "壁纸参数超出范围：" + key)
            return value
        }
    }
}
