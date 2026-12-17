package dev.flutterlauncher.home

import android.content.ComponentName
import java.io.IOException
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

internal class BackupFields(private val options: BackupProfiles.Options, private val owner: Long) {
    fun includesScope(instance: String): Boolean = when {
        instance.isEmpty() || options.personal -> true
        AppNames.owns(instance) || IconSets.owns(instance) -> options.settings
        else -> options.instances
    }

    fun encode(instance: String, key: String, text: String, kind: Int, photos: MutableSet<String>): JSONObject? {
        val row = JSONObject().put("type", "value").put("key", key).put("kind", kind)
        if (instance.isNotEmpty()) return row.put("text", text)
        if (key == "wallpaperPath" || !options.settings && key !in layout && key !in WallpaperLayout.KEYS) return null
        val value = when (key) {
            "homeArrangement" -> if (options.personal || options.instances) text else withoutShortcutHandles(text)
            "wallpaperAsset" -> {
                if (!options.photos) return null
                if (digest.matches(text)) photos.add(text)
                text
            }
            "wallpaperMode" -> if (text == "photo" && !options.photos) "system" else text
            "pins" -> {
                portablePins(text)?.let { return row.put("pins", it) }
                text
            }
            else -> text
        }
        return row.put("text", value)
    }

    private fun withoutShortcutHandles(text: String): String {
        val doc = try { JSONObject(text) } catch (_: JSONException) { return text }
        val order = doc.optJSONArray("order") ?: return text
        val filtered = JSONArray()
        for (index in 0 until order.length()) {
            val item = order.get(index)
            if (item !is String || !item.startsWith("shortcut/") || !PinnedShortcuts.validHandle(item.removePrefix("shortcut/")))
                filtered.put(item)
        }
        return if (order.length() == filtered.length()) text else doc.put("order", filtered).toString()
    }

    private fun portablePins(text: String): JSONArray? {
        val input = try { JSONArray(text) } catch (_: JSONException) { return null }
        val result = JSONArray()
        var translated = false
        for (index in 0 until input.length()) {
            val id = input.get(index) as? String ?: return null
            val colon = id.indexOf(':')
            val serial = if (colon > 0) id.substring(0, colon).toLongOrNull() else null
            val component = id.substring(colon + 1)
            if (serial != null && ComponentName.unflattenFromString(component) != null) {
                result.put(JSONObject().put("component", component).put("owner", serial == owner))
                translated = true
            } else result.put(id)
        }
        return result.takeIf { translated }
    }

    companion object {
        private val layout = setOf("controlWidth", "curvature", "loop", "isolateLetter", "fadeGroups", "mergeTargets",
            "groupLabels", "indexOffset", "railRange", "leftHanded", "searchOnRelease", "appsOnRelease", "widgets",
            "pins", "homeArrangement")
        private val digest = Regex("[0-9a-f]{64}")

        @JvmStatic fun restoredPins(pins: JSONArray, owner: Long): String {
            val result = JSONArray()
            for (index in 0 until pins.length()) {
                val item = pins.get(index)
                if (item is String) result.put(item) else {
                    val pin = pins.getJSONObject(index)
                    val component = pin.getString("component")
                    if (ComponentName.unflattenFromString(component) == null) throw IOException("备份中的应用引用无效")
                    val serial = if (pin.getBoolean("owner")) owner else -1L
                    result.put("$serial:$component")
                }
            }
            return result.toString()
        }
    }
}
