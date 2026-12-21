package dev.flutterlauncher.home

import android.content.ContentValues
import android.content.Context
import android.graphics.BitmapFactory
import android.os.Build
import android.os.ParcelFileDescriptor
import android.provider.MediaStore
import org.json.JSONObject
import java.io.DataInputStream
import java.io.File
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

internal object RenderMedia {
    // Compact waypoints keep long gestures within the console request limit.
    // Expand only once and reject overlaps before sending any input.
    internal fun timeline(args: JSONObject, count: Int, fixed: Boolean): Map<Int, List<JSONObject>> {
        val events = args.optJSONArray("events") ?: return emptyMap()
        val result = mutableMapOf<Int, MutableList<JSONObject>>()
        val occupied = BooleanArray(count)
        for (i in 0 until events.length()) {
            val event = events.getJSONObject(i)
            val start = event.getInt("frame")
            require(!fixed && start in 0 until count)
            if (!event.has("drag")) {
                val input = event.getJSONObject("control")
                require(input.optString("action") != "_touch")
                result.getOrPut(start) { mutableListOf() }.add(input)
                continue
            }
            require(!event.has("control") && args.optString("clock", "fixed") == "fixed")
            val path = event.getJSONArray("drag")
            require(path.length() >= 2)
            var previous = -1
            var x = 0.0
            var y = 0.0
            for (j in 0 until path.length()) {
                val point = path.getJSONArray(j)
                val offset = point.getInt(0)
                val endX = point.getDouble(1)
                val endY = point.getDouble(2)
                require(point.length() == 3 && point.getDouble(0) == offset.toDouble() &&
                    offset > previous && offset < count - start && (j > 0 || offset == 0) &&
                    endX in 0.0..1.0 && endY in 0.0..1.0)
                for (n in previous + 1..offset) {
                    val frame = start + n
                    require(!occupied[frame]) { "Overlapping drags at frame $frame" }
                    occupied[frame] = true
                    val t = (n - previous).toDouble() / (offset - previous)
                    val phase = when {
                        n == 0 -> "down"
                        j == path.length() - 1 && n == offset -> "up"
                        else -> "move"
                    }
                    result.getOrPut(frame) { mutableListOf() }.add(JSONObject().put("action", "_touch")
                        .put("phase", phase).put("x", x + (endX - x) * t).put("y", y + (endY - y) * t))
                }
                previous = offset
                x = endX
                y = endY
            }
        }
        return result
    }

    private class Job(val owner: String, val scope: String) {
        val cancelled = AtomicBoolean()
        @Volatile var status: Map<String, Any> = mapOf("state" to "queued")
    }
    private val jobs = ConcurrentHashMap<String, Job>()
    private val active = ConcurrentHashMap.newKeySet<String>()

    fun cancel(owner: String) {
        jobs.values.filter { it.owner == owner }.forEach { it.cancelled.set(true) }
    }

    fun publish(context: Context, source: java.io.InputStream, filename: String, movie: Boolean): String {
        val directory = if (movie) "Movies" else "Pictures"
        if (Build.VERSION.SDK_INT < 29) {
            val dest = File(checkNotNull(context.getExternalFilesDir(directory)), filename)
            dest.outputStream().use { source.copyTo(it) }
            return dest.path
        }
        val resolver = context.contentResolver
        val collection = if (movie) MediaStore.Video.Media.EXTERNAL_CONTENT_URI else MediaStore.Images.Media.EXTERNAL_CONTENT_URI
        val fields = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, filename)
            put(MediaStore.MediaColumns.MIME_TYPE, if (movie) "video/mp4" else "image/png")
            put(MediaStore.MediaColumns.RELATIVE_PATH, "$directory/LauncherStudio")
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        val uri = checkNotNull(resolver.insert(collection, fields))
        try {
            checkNotNull(resolver.openOutputStream(uri)).use { out -> source.copyTo(out) }
            fields.clear()
            fields.put(MediaStore.MediaColumns.IS_PENDING, 0)
            check(resolver.update(uri, fields, null, null) == 1)
            return uri.toString()
        } catch (e: Exception) {
            resolver.delete(uri, null, null)
            throw e
        }
    }

    fun invoke(context: Context, project: String, owner: String, scope: String, op: String, args: JSONObject, fixed: Boolean,
               event: (JSONObject) -> Unit, live: ((JSONObject) -> Pair<CaptureLayers.Pixels, String>)? = null,
               recording: CaptureLayers.Recording? = null,
               open: (JSONObject) -> ParcelFileDescriptor): Map<String, Any> {
        if (op == "status" || op == "cancel") {
            val id = args.getString("job")
            val job = jobs[id]?.takeIf { it.owner == owner && it.scope == scope }
                ?: throw HostError("session_missing", "Unknown recording")
            if (op == "cancel") job.cancelled.set(true)
            return job.status + ("job" to id)
        }
        val gallery = args.optBoolean("gallery")
        val local = project == ProfileStore.BUILTIN || project == "scratch"
        val generation = if (!local) DraftTransfer(context, project).generation() else ""
        fun save(source: File, filename: String, movie: Boolean): Map<String, Any> {
            val path = "renders/" + (if (movie) "videos/" else "images/") + filename
            val result = mutableMapOf<String, Any>("file" to path)
            if (local) {
                val dest = File(context.getExternalFilesDir(null) ?: context.filesDir, "$project/$path")
                dest.parentFile!!.mkdirs()
                source.copyTo(dest)
                result["file"] = dest.path
            } else kotlinx.coroutines.runBlocking(kotlinx.coroutines.Dispatchers.IO) {
                withRunner(context) { endpoint, _ ->
                    ParcelFileDescriptor.open(source, ParcelFileDescriptor.MODE_READ_ONLY).use {
                        endpoint.saveRender(dev.flutterlauncher.contract.IRunner.PROTOCOL_VERSION, project, generation, filename, it)
                    }
                }
            }
            if (gallery) {
                try {
                    result["uri"] = source.inputStream().use { publish(context, it, filename, movie) }
                } catch (e: Exception) {
                    result["galleryError"] = (e.message ?: e.javaClass.simpleName).take(240)
                }
            }
            return result
        }
        val scale = args.optDouble("scale", 1.0)
        require(scale in 0.1..4.0)
        val request = JSONObject().put("scale", scale).put("element", args.optJSONObject("element"))
        val id = UUID.randomUUID().toString()
        val base = args.optString("name", "Launcher").replace(Regex("[^\\p{L}\\p{N} _-]"), "_").take(60) + "-" + id.take(8)
        val app = context.applicationContext
        if (op == "save") {
            val temp = File.createTempFile("still-", ".png", app.cacheDir)
            try {
                if (live != null) {
                    val (pixels, layer) = live(request.put("raw", true))
                    val image = pixels.bitmap()
                    try {
                        temp.outputStream().use { check(image.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it)) }
                    } finally { image.recycle() }
                    return save(temp, "$base.png", false) + mapOf("state" to "done", "layer" to layer,
                        "width" to pixels.width, "height" to pixels.height)
                }
                ParcelFileDescriptor.AutoCloseInputStream(open(request)).use { input ->
                    val bytes = ModelInput.read(app, input, 40 * 1024 * 1024)
                    temp.writeBytes(bytes)
                }
                val size = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                BitmapFactory.decodeFile(temp.path, size)
                require(size.outMimeType == "image/png" && size.outWidth > 0 && size.outHeight > 0)
                return save(temp, "$base.png", false) + mapOf("state" to "done",
                    "width" to size.outWidth, "height" to size.outHeight)
            } finally { temp.delete() }
        }
        require(op == "record")
        val count = args.getInt("frames")
        val fps = args.optInt("fps", 30)
        val step = args.optLong("stepUs", 0)
        val codec = args.optString("codec", "hevc")
        val rate = args.optInt("bitrate", 8000000)
        val bg = args.optInt("background", 0)
        require(count in 2..3600 && fps in 1..120 && step in 0L..10000000L && (fixed || step == 0L) &&
            rate in 100000..100000000 && codec in setOf("av1","h264","hevc"))
        val timeline = timeline(args, count, fixed)
        val clock = args.optString("clock", if (fixed || timeline.isNotEmpty()) "fixed" else "realtime")
        require(clock == "fixed" || (!fixed && clock == "realtime"))
        val playback = if (!fixed && clock == "fixed") requireNotNull(recording) else null
        jobs.entries.removeIf { jobs.size >= 64 && it.value.status["state"] !in listOf("queued", "recording") }
        if (active.size >= 3 || !active.add(scope)) throw HostError("busy", "Recording active")
        val job = Job(owner, scope)
        jobs[id] = job
        thread(name = "media-$id", isDaemon = true) {
            val temp = File(app.cacheDir, "$id.mp4")
            try {
                request.put("raw", true)
                val start = System.nanoTime()
                val originNs = android.os.SystemClock.elapsedRealtimeNanos()
                val layers = linkedSetOf<String>()
                var encoderName: String
                var w = 0
                var h = 0
                FrameEncoder(temp, codec, fps, rate, bg).use { encoder ->
                    var buffer = ByteArray(0)
                    for (index in 0 until count) {
                        check(!job.cancelled.get())
                        val controls = timeline[index].orEmpty()
                        if (clock == "fixed") {
                            val timeUs = if (step == 0L) index * 1000000L / fps else index * step
                            val timing = if (fixed) request else JSONObject()
                            timing.put("frame", index).put("timeUs", timeUs).put("clockNs", originNs + timeUs * 1000)
                            playback?.prepare(timing, request.put("redraw", controls.isNotEmpty()))
                        } else {
                            val delay = (start + index * 1000000000L / fps - System.nanoTime()) / 1000000
                            if (delay > 0) Thread.sleep(delay)
                        }
                        for (input in controls) {
                            check(!job.cancelled.get())
                            try {
                                event(input)
                            } catch (e: Exception) {
                                error("frame $index ${input.optString("action")}: ${e.message}")
                            }
                        }
                        if (live != null) {
                            val (pixels, layer) = live(request)
                            layers += layer
                            w = pixels.width
                            h = pixels.height
                            buffer = pixels.bytes
                        } else DataInputStream(ParcelFileDescriptor.AutoCloseInputStream(open(request)).buffered(65536)).use { input ->
                            w = input.readInt()
                            h = input.readInt()
                            require(w in 2..8192 && h in 2..8192 && w*h <= 9000000)
                            if (buffer.size != w*h*4) buffer = ByteArray(w*h*4)
                            input.readFully(buffer)
                        }
                        encoder.write(index, buffer, w, h)
                        job.status = mapOf("state" to "recording", "frames" to index+1, "clock" to clock)
                    }
                    playback?.close()
                    encoder.finish(count)
                    encoderName = encoder.name
                }
                check(!job.cancelled.get())
                job.status = mapOf("state" to "done", "frames" to count, "width" to (w and -2), "height" to (h and -2),
                    "fps" to fps, "clock" to clock, "encoder" to encoderName, "codec" to codec) + save(temp, "$base.mp4", true) +
                    if (layers.isEmpty()) emptyMap() else mapOf("layer" to (layers.singleOrNull() ?: "mixed"))
            } catch (e: Exception) {
                job.status = mapOf("state" to if (job.cancelled.get()) "cancelled" else "failed",
                    "error" to (e.message ?: e.javaClass.simpleName).take(240))
            } finally {
                playback?.close()
                if (fixed) runCatching { open(JSONObject().put("resume", true)).close() }
                active.remove(scope)
                temp.delete()
            }
        }
        return mapOf("state" to "queued", "job" to id)
    }
}
