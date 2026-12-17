package dev.flutterlauncher.home

import java.util.ArrayList
import java.util.LinkedHashSet

@JvmRecord
internal data class IconRoutes(val rules: Map<String, Any?>) {
    fun chain(source: String): List<String> {
        if (SYSTEM == source) return emptyList()
        val seen = LinkedHashSet<String>()
        var current = source
        while (SYSTEM != current && seen.add(current)) current = rules.getOrDefault(current, SYSTEM) as String
        return ArrayList(seen)
    }
    fun checkFallback(source: String, target: String) {
        val seen = HashSet<String>()
        seen.add(source)
        var current = target
        while (SYSTEM != current) {
            if (!seen.add(current)) throw HostError("invalid_argument", "图标来源不能循环替补")
            current = rules.getOrDefault(current, SYSTEM) as String
        }
    }
    companion object {
        const val SYSTEM = "system"
        @JvmStatic fun requested(entry: Map<*, *>?, legacy: IconPacks.Style): String {
            val id = entry?.get("source") as? String
            return if (id != null) source(id) else if (legacy.pack.isEmpty()) SYSTEM else "apk:" + legacy.pack
        }
        @JvmStatic fun source(id: String?): String {
            if (SYSTEM == id) return SYSTEM
            if (id != null && id.startsWith("set:")) IconSets.name(id.substring(4))
            else if (id != null && id.startsWith("apk:")) IconSets.pkg(id.substring(4))
            else throw HostError("invalid_argument", "无效的图标来源")
            return id
        }
        @JvmStatic fun validate(source: String, fallback: String) {
            if (SYSTEM == source(source)) throw HostError("invalid_argument", "系统图标已是最终来源")
            source(fallback)
        }
    }
}
