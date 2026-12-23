package dev.atelier.launcher

import org.json.JSONObject
import java.io.IOException
import java.nio.file.Path

/** A missing targets member is the only legacy case. Never infer a missing role. */
object OutputTargets {
    const val HOME = "launcher"
    const val PAPER = "wallpaper"
    private val symbol = Regex("[A-Za-z_][A-Za-z_0-9]{0,127}")

    fun read(doc: JSONObject): JSONObject {
        if (!doc.has("targets")) return JSONObject().put(HOME, "main")
        val targets = doc.optJSONObject("targets") ?: throw IOException("Invalid targets")
        if (targets.length() !in 1..2 || targets.keys().asSequence().any {
                it !in setOf(HOME, PAPER) || targets.opt(it) !is String || !symbol.matches(targets.getString(it))
            }) throw IOException("Invalid launcher/wallpaper entry point")
        return targets
    }

    // Old builds guarantee home only. Require a literal boolean opt-in for lock.
    fun wallpaperSupport(doc: JSONObject): JSONObject {
        val support = if (doc.has("wallpaperSupport")) doc.optJSONObject("wallpaperSupport")
            ?: throw IOException("Invalid wallpaperSupport") else JSONObject()
        if (support.keys().asSequence().any { it !in setOf("home", "lock") || support.opt(it) !is Boolean })
            throw IOException("Invalid wallpaperSupport")
        return JSONObject().put("home", support.optBoolean("home", true))
            .put("lock", support.optBoolean("lock", false))
    }

    fun build(directory: Path) = read(JSONObject(directory.resolve("build.json").toFile().readText()))

    fun validate(entry: Path, targets: JSONObject) {
        val source = entry.toFile().readText()
        for (role in targets.keys()) {
            val name = targets.getString(role)
            if (name == "main") continue
            val pattern = Regex("""(?m)^\s*@pragma\s*\(\s*['"]vm:entry-point['"]\s*\)\s*(?:(?:void|dynamic|Future\s*<\s*void\s*>)\s+)?$name\s*\(\s*\)""")
            if (!pattern.containsMatchIn(source)) throw IOException("$role requires @pragma('vm:entry-point') void $name() in $entry")
        }
    }
}
