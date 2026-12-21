package dev.flutterlauncher.home

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Rect
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.system.Os
import android.system.OsConstants
import android.system.StructPollfd
import dev.flutterlauncher.contract.IRendererTool
import org.json.JSONObject
import java.io.DataInputStream
import java.nio.ByteBuffer
import kotlin.math.roundToInt

/** Re-evaluate visible layers for each frame. Never pair engines by project alone. */
internal object CaptureLayers {
    data class Plan(val layer: String, val front: String, val back: String? = null, val x: Int = 0, val y: Int = 0)
    data class Target(val session: String, val role: String, val visible: Boolean, val x: Int = 0, val y: Int = 0)

    fun select(anchor: Target, peers: List<Target>, layer: String, element: Boolean): Plan {
        fun single(t: Target) = Plan(t.role, t.session)
        fun missing(role: String): Nothing = throw HostError("surface_unavailable", "No matching $role layer")
        if (element && layer == "composite") throw HostError("invalid_argument", "Choose one layer for an element")
        if (element && layer == "auto") return single(anchor)
        fun target(role: String): Target? {
            if (anchor.role == role) return anchor
            val matches = peers.filter { it.role == role }
            return matches.singleOrNull() ?: matches.singleOrNull { it.visible }
        }
        val home = target("launcher")
        val paper = target("wallpaper")
        return when (layer) {
            "launcher" -> single(home ?: missing(layer))
            "wallpaper" -> single(paper ?: missing(layer))
            "composite" -> Plan(layer, home?.session ?: missing("launcher"),
                paper?.session ?: missing("wallpaper"), paper.x, paper.y)
            "auto" -> when {
                home == null -> single(anchor)
                paper == null || !paper.visible -> single(home)
                !home.visible -> single(paper)
                else -> Plan("composite", home.session, paper.session, paper.x, paper.y)
            }
            else -> throw HostError("invalid_argument", "Unknown layer")
        }
    }

    fun resolve(context: Context, project: String, session: String, layer: String, element: Boolean, desktop: Boolean): Plan {
        val targets = DartAgentTools.targets(project)
        val current = targets.singleOrNull { it.getString("provider") == session }
            ?: throw HostError("preview_unavailable", "Instance closed")
        val live = current.getString("mode") == "desktop"
        if (live && !desktop) throw HostError("undeclared", "Preview required")
        val peers = if (live) {
            targets.filter { it.getString("mode") == "desktop" && it.optInt("display") == current.optInt("display") }
                .map { Target(it.getString("provider"), it.getString("target"), it.optBoolean("enabled", true),
                    it.optInt("x"), it.optInt("y")) }
        } else {
            val rows = PreviewLayers.list(context).filter { it.getString("project") == project }
            val group = rows.singleOrNull { it.getString("session") == session }?.getString(PreviewLayers.GROUP)
            rows.filter { group != null && it.getString(PreviewLayers.GROUP) == group }.map {
                Target(it.getString("session")!!, it.getString(PreviewLayers.ROLE)!!, it.getBoolean(PreviewLayers.SHOW))
            }
        }
        val anchor = peers.firstOrNull { it.session == session } ?: Target(session, current.getString("target"), true)
        // In a desktop window enabled means SHOW_WALLPAPER, not launcher visibility.
        if (live && layer == "auto" && !element) {
            val launcher = peers.singleOrNull { it.role == "launcher" }
            if (launcher != null && !launcher.visible) return Plan("launcher", launcher.session)
        }
        return select(anchor, peers, layer, element)
    }

    class Pixels(val width: Int, val height: Int, val bytes: ByteArray) {
        fun opaque(): Boolean {
            for (i in 3 until bytes.size step 4) if (bytes[i] != (-1).toByte()) return false
            return true
        }

        fun bitmap() = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888).apply {
            copyPixelsFromBuffer(ByteBuffer.wrap(bytes))
        }

        fun overlay(paper: Pixels, dx: Int, dy: Int) {
            if (width == paper.width && height == paper.height) {
                blend(bytes, paper.bytes)
                return
            }
            val bg = paper.bitmap()
            val fg = bitmap()
            val output = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
            try {
                val canvas = Canvas(output)
                if (paper.width >= width && paper.height >= height) {
                    canvas.drawBitmap(bg, dx.coerceIn(width - paper.width, 0).toFloat(),
                        dy.coerceIn(height - paper.height, 0).toFloat(), null)
                } else canvas.drawBitmap(bg, null, Rect(0, 0, width, height), Paint(Paint.FILTER_BITMAP_FLAG))
                canvas.drawBitmap(fg, 0f, 0f, null)
                output.copyPixelsToBuffer(ByteBuffer.wrap(bytes))
            } finally { bg.recycle(); fg.recycle(); output.recycle() }
        }
    }

    // Flutter rawRgba and the encoder both use premultiplied channels.
    fun blend(front: ByteArray, back: ByteArray) {
        for (i in front.indices step 4) {
            val weight = 255 - (front[i + 3].toInt() and 255)
            if (weight == 0) continue
            for (c in i..i+3) {
                val v = (front[c].toInt() and 255) + ((back[c].toInt() and 255) * weight + 127) / 255
                front[c] = v.coerceAtMost(255).toByte()
            }
        }
    }

    private fun <T> receive(fd: ParcelFileDescriptor, block: (DataInputStream) -> T): T =
        DataInputStream(ParcelFileDescriptor.AutoCloseInputStream(fd).buffered(65536)).use {
            val poll = StructPollfd().apply {
                this.fd = fd.fileDescriptor
                events = OsConstants.POLLIN.toShort()
            }
            if (Os.poll(arrayOf(poll), 10000) == 0) throw HostError("capture_timeout", "Frame timed out")
            block(it)
        }

    private fun read(fd: ParcelFileDescriptor, previous: Pixels?): Pixels =
        receive(fd) {
            val w = it.readInt()
            val h = it.readInt()
            require(w in 1..16384 && h in 1..16384 && w*h <= 9000000)
            val pixels = previous?.takeIf { p -> p.width == w && p.height == h } ?: Pixels(w, h, ByteArray(w*h*4))
            it.readFully(pixels.bytes)
            pixels
        }

    /** Step every participating engine before controls run, even when an opaque
     * foreground lets Reader skip copying wallpaper pixels. */
    class Recording(val anchor: String, val resolve: () -> Plan,
                    val open: (String, JSONObject) -> ParcelFileDescriptor) : AutoCloseable {
        private val engines = linkedSetOf<String>()
        private val token = java.util.UUID.randomUUID().toString()
        var plan: Plan? = null
            private set

        fun prepare(timing: JSONObject, pixels: JSONObject) {
            val current = resolve()
            plan = current
            val request = timing.put("prepare", true).put("recording", token)
            for (id in listOfNotNull(anchor, current.front, current.back).distinct()) {
                engines.add(id)
                receive(open(id, request)) {
                    check(it.read() == 1) { "Fixed clock unavailable. Update SDK and rebuild the target." }
                }
            }
            pixels.put("recording", token)
        }

        override fun close() {
            val resume = JSONObject().put("resume", true).put("recording", token)
            for (id in engines) runCatching { receive(open(id, resume)) { it.read() } }
            engines.clear()
        }
    }

    class Reader {
        private var primary: Pixels? = null
        private var background: Pixels? = null
        var layer = ""
            private set

        fun frame(plan: Plan, scale: Double, auto: Boolean, open: (String) -> ParcelFileDescriptor): Pixels {
            val pixels = read(open(plan.front), primary)
            primary = pixels
            layer = plan.layer
            if (plan.back != null) {
                // A launcher may paint its own fallback even while the wallpaper engine is alive.
                if (auto && pixels.opaque()) {
                    layer = "launcher"
                    return pixels
                }
                val paper = read(open(plan.back), background)
                background = paper
                pixels.overlay(paper, (plan.x * scale).roundToInt(), (plan.y * scale).roundToInt())
            }
            return pixels
        }
    }

    // Preview and desktop attachments are requested outside the registry process.
    fun attachment(context: Context, project: String, session: String, layer: String, desktop: Boolean,
                   scale: Double): Pair<Bitmap, String>? {
        val input = JSONObject().put("layer", layer)
        val result = context.contentResolver.call(ModelProvider.URI, "capture.layers", project, Bundle().apply {
            putString("session", session)
            putBoolean("desktop", desktop)
            putString("json", input.toString())
        }) ?: throw HostError("surface_unavailable", "No frame provider")
        result.getString("error")?.let {
            if (it == "preview_unavailable" && layer == "auto") return null
            throw HostError(it, result.getString("message").orEmpty())
        }
        val plan = Plan(result.getString("layer")!!, "front", if (result.containsKey("back")) "back" else null,
            result.getInt("x"), result.getInt("y"))
        val request = JSONObject().put("raw", true).put("scale", scale)
        val reader = Reader()
        val pixels = reader.frame(plan, scale, layer == "auto") {
            DartAgentTools.frame(IRendererTool.Stub.asInterface(checkNotNull(result.getBinder(it))), request)
        }
        return pixels.bitmap() to reader.layer
    }
}
