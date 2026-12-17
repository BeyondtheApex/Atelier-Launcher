package dev.flutterlauncher.home

import java.util.LinkedHashMap

data class WallpaperLayout(private val modeValue: String, private val assetValue: String?, private val xValue: Double,
                           private val yValue: Double, private val zoomValue: Double, private val shadeValue: Double) {
    fun mode() = modeValue
    fun asset() = assetValue
    fun x() = xValue
    fun y() = yValue
    fun zoom() = zoomValue
    fun shade() = shadeValue
    fun mode(next: String) = if (next == "system" || next == "gradient" || next == "photo") WallpaperLayout(next, assetValue, xValue, yValue, zoomValue, shadeValue) else throw HostError("invalid_argument", "未知壁纸模式")
    fun settings(): Map<String, String> = LinkedHashMap<String, String>().apply {
        put("wallpaperMode", modeValue)
        assetValue?.let { put("wallpaperAsset", it) }
        put("wallpaperX", xValue.toString()); put("wallpaperY", yValue.toString()); put("wallpaperZoom", zoomValue.toString()); put("wallpaperShade", shadeValue.toString())
    }
    fun result(assets: WallpaperAssets) = result(modeValue != "photo" || assets.resolve(assetValue) != null)
    fun result(available: Boolean): Map<String, Any?> = linkedMapOf("mode" to modeValue, "asset" to assetValue,
        "available" to available, "centerX" to xValue, "centerY" to yValue, "zoom" to zoomValue, "shade" to shadeValue)
    companion object {
        @JvmField val KEYS = listOf("wallpaperMode", "wallpaperAsset", "wallpaperX", "wallpaperY", "wallpaperZoom", "wallpaperShade")
        @JvmStatic fun read(row: Map<String, *>): WallpaperLayout {
            val mode = when (row["wallpaperMode"]) { "photo" -> "photo"; "gradient" -> "gradient"; else -> "system" }
            val id = (row["wallpaperAsset"] as? String)?.takeIf { it.matches(Regex("[0-9a-f]{64}")) }
            return WallpaperLayout(mode, id, number(row["wallpaperX"], .5, 0.0, 1.0), number(row["wallpaperY"], .5, 0.0, 1.0), number(row["wallpaperZoom"], 1.0, 1.0, 8.0), number(row["wallpaperShade"], 0.0, 0.0, 1.0))
        }
        @JvmStatic fun photo(asset: String) = WallpaperLayout("photo", asset, .5, .5, 1.0, 0.0)
        private fun number(raw: Any?, fallback: Double, min: Double, max: Double): Double = (raw as? String)?.toDoubleOrNull()?.takeIf { it.isFinite() && it >= min && it <= max } ?: fallback
    }
}
