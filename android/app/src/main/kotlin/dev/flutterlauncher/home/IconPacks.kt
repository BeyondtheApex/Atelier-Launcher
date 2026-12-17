package dev.flutterlauncher.home

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.Resources
import android.graphics.*
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Drawable
import android.util.LruCache
import android.util.Xml
import android.view.InflateException
import org.xmlpull.v1.XmlPullParser
import org.xmlpull.v1.XmlPullParserException
import java.io.IOException

/** Read ADW-style appfilter resources without launching the package. */
internal class IconPacks(context: Context) {
    private val packages = context.packageManager
    private val mappings = LruCache<String, Map<ComponentName, String>>(3)
    private val discovered = LruCache<String, Boolean>(16)
    private var generation = 0

    fun list(): List<Map<String, String>> {
        val found = sortedMapOf<String, Map<String, String>>()
        for (action in actions) for (match in packages.queryIntentActivities(Intent(action), 0)) {
            val name = match.activityInfo.packageName
            found.getOrPut(name) { mapOf("package" to name, "label" to match.loadLabel(packages).toString()) }
        }
        return found.values.toList()
    }

    @Synchronized fun clear() {
        generation++
        mappings.evictAll()
        discovered.evictAll()
    }

    private fun supports(pack: String, observed: Int): Boolean {
        discovered.get(pack)?.let { return it }
        val found = actions.any { packages.queryIntentActivities(Intent(it).setPackage(pack), 0).isNotEmpty() }
        synchronized(this) { if (observed == generation) discovered.put(pack, found) }
        return found
    }

    fun resolve(style: Style, component: ComponentName, density: Int): Drawable? {
        val pack = style.pack
        if (pack.isEmpty()) return null
        val observed = synchronized(this) { generation }
        try {
            if (!supports(pack, observed)) return null
            val resources = packages.getResourcesForApplication(pack)
            val name = if (style.drawable.isEmpty()) mappings(pack, resources, observed)[component] ?: return null else style.drawable
            val id = resources.getIdentifier(name, "drawable", pack)
            return if (id == 0) null else resources.getDrawableForDensity(id, density, null)
        } catch (error: Exception) {
            if (error is PackageManager.NameNotFoundException || error is Resources.NotFoundException || error is IOException ||
                error is XmlPullParserException || error is InflateException || error is SecurityException) return null
            throw error
        }
    }

    private fun mappings(pack: String, resources: Resources, observed: Int): Map<ComponentName, String> {
        mappings.get(pack)?.let { return it }
        val result = mutableMapOf<ComponentName, String>()
        val id = resources.getIdentifier("appfilter", "xml", pack)
        if (id != 0) resources.getXml(id).use { read(it, result) }
        else resources.assets.open("appfilter.xml").use { stream ->
            val parser = Xml.newPullParser()
            parser.setInput(stream, null)
            read(parser, result)
        }
        synchronized(this) { if (observed == generation) mappings.put(pack, result) }
        return result
    }

    @Throws(Exception::class) fun icons(pack: String): Collection<String> =
        mappings(pack, packages.getResourcesForApplication(pack), synchronized(this) { generation }).values

    @JvmRecord data class Style(val pack: String, val drawable: String, val crop: String, val tint: Int?) {
        companion object {
            @JvmField val SYSTEM = Style("", "", "original", null)
            @JvmStatic fun from(value: Map<*, *>?): Style {
                if (value.isNullOrEmpty()) return SYSTEM
                val source = (value["source"] as? String)?.let(IconRoutes::source)
                val pack = if (source?.startsWith("apk:") == true) source.substring(4) else (value["pack"] as? String).orEmpty()
                val drawable = (value["drawable"] as? String).orEmpty()
                val crop = value["crop"] as? String ?: "original"
                if (pack.length > 255 || pack.isNotEmpty() && !pack.matches(Regex("[a-zA-Z0-9_]+(?:[.][a-zA-Z0-9_]+)+")) ||
                    drawable.isNotEmpty() && (pack.isEmpty() || !drawable.matches(Regex("[a-z][a-z0-9_]{0,126}"))) ||
                    crop !in setOf("original", "circle", "rounded")) throw HostError("invalid_argument", "无效的图标包或裁切形状")
                val color = value["tint"] as Number?
                if (color != null && color.toLong() !in 0..0xffffffffL) throw HostError("invalid_argument", "图标颜色超出 ARGB 范围")
                return Style(pack, drawable, crop, color?.toInt())
            }
        }
    }

    companion object {
        private val actions = listOf("org.adw.launcher.THEMES", "com.novalauncher.THEME")

        private fun read(parser: XmlPullParser, result: MutableMap<ComponentName, String>) {
            while (true) {
                val event = parser.next()
                if (event == XmlPullParser.END_DOCUMENT) return
                if (event != XmlPullParser.START_TAG || parser.name != "item") continue
                val target = parser.getAttributeValue(null, "component") ?: continue
                val drawable = parser.getAttributeValue(null, "drawable")
                if (drawable.isNullOrEmpty()) continue
                ComponentName.unflattenFromString(target.removeSurrounding("ComponentInfo{", "}"))?.let { result[it] = drawable }
                if (result.size > 50000) throw IOException("图标包映射过大")
            }
        }

        @JvmStatic fun render(resources: Resources, image: Drawable, style: Style, size: Int): Drawable {
            if (style.tint == null && style.crop == "original") return image
            val bitmap = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(bitmap)
            val drawable = image.mutate()
            style.tint?.let(drawable::setTint)
            drawable.setBounds(0, 0, size, size)
            if (style.crop == "original") drawable.draw(canvas) else {
                val mask = Paint(Paint.ANTI_ALIAS_FLAG)
                val edge = size.toFloat()
                val radius = if (style.crop == "circle") edge / 2 else edge * 0.22f
                canvas.drawRoundRect(0f, 0f, edge, edge, radius, radius, mask)
                mask.xfermode = PorterDuffXfermode(PorterDuff.Mode.SRC_IN)
                val layer = canvas.saveLayer(0f, 0f, edge, edge, mask)
                drawable.draw(canvas)
                canvas.restoreToCount(layer)
            }
            return BitmapDrawable(resources, bitmap)
        }
    }
}
