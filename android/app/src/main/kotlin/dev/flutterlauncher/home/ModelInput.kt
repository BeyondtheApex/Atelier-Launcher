package dev.flutterlauncher.home

import android.content.Context
import android.util.Base64
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import org.json.JSONArray
import org.json.JSONObject

internal object ModelInput {
    data class Payload(val messages: JSONArray, val summary: String)
    private const val IMAGE_BYTES = 4 * 1024 * 1024
    private const val TEXT_BYTES = 256 * 1024
    private const val TOTAL_BYTES = 6 * 1024 * 1024

    fun prepare(context: Context, project: String, profile: ModelStore.Profile, args: JSONObject, stream: Boolean): Payload {
        val attachments = args.optJSONArray("attachments") ?: JSONArray()
        if (attachments.length() > 8) fail(context, "invalid_argument", R.string.model_input_eight)
        for (index in 0 until attachments.length()) {
            val type = attachments.getJSONObject(index).getString("type")
            val allowed = when (type) {
                "source" -> profile.source
                "image", "capture" -> profile.images
                "log" -> profile.logs
                else -> fail(context, "invalid_argument", R.string.model_input_unknown)
            }
            if (!allowed) fail(context, "attachment_denied", R.string.model_input_denied)
        }
        if (stream && !profile.streaming) fail(context, "unsupported", R.string.model_input_stream)
        val input = args.getJSONArray("messages")
        if (input.length() !in 1..128) fail(context, "invalid_argument", R.string.model_input_count)
        val messages = JSONArray()
        var characters = 0L
        for (index in 0 until input.length()) {
            val msg = input.getJSONObject(index)
            val role = msg.getString("role")
            val content = msg.opt("content")
            if (role !in setOf("user", "assistant", "system") || content !is String)
                fail(context, "invalid_argument", R.string.model_input_content)
            messages.put(JSONObject().put("role", role).put("content", content))
            characters += content.length
        }
        val summary = StringBuilder(context.getString(R.string.model_input_summary, input.length(), characters))
        if (attachments.length() > 0) {
            val parts = collect(context, project, attachments, summary)
            messages.put(JSONObject().put("role", "user").put("content", parts))
        }
        return Payload(messages, summary.toString())
    }

    private fun collect(context: Context, project: String, items: JSONArray, summary: StringBuilder): JSONArray {
        val parts = JSONArray()
        var total = 0
        for (index in 0 until items.length()) {
            val item = items.getJSONObject(index)
            val type = item.getString("type")
            val path = item.getString("path")
            if (path.length > 512 || '\\' in path || path.any { it.code < 32 }) fail(context, "invalid_argument", R.string.model_input_path)
            val image = type == "image" || type == "capture"
            val bytes = if (type == "log") {
                if (!path.endsWith(".log")) fail(context, "invalid_argument", R.string.model_input_path)
                ProjectLogs(context, project).input(path.removeSuffix(".log")).use { read(context, it, TEXT_BYTES) }
            } else if (type == "source" || type == "image") {
                val payload = DraftTransfer(context, project).metadata("project.attachment", mapOf("path" to path))
                Base64.decode(payload.getString("content"), Base64.NO_WRAP).also {
                    if (it.size > if (image) IMAGE_BYTES else TEXT_BYTES) fail(context, "too_large", R.string.model_input_large)
                }
            } else {
                if (!path.matches(Regex("[0-9a-f-]{36}\\.png"))) fail(context, "invalid_argument", R.string.model_input_capture)
                val file = resolve(context, PreviewCapture.directory(context, project).toPath(), path)
                Files.newInputStream(file).use { read(context, it, IMAGE_BYTES) }
            }
            total += bytes.size
            if (total > TOTAL_BYTES) fail(context, "too_large", R.string.model_input_total)
            summary.append('\n').append(type).append(" · ").append(path).append(" · ").append(bytes.size).append(" B")
            if (image) {
                val mime = when {
                    bytes.size > 8 && bytes[0] == 0x89.toByte() && bytes[1] == 'P'.code.toByte() &&
                        bytes[2] == 'N'.code.toByte() && bytes[3] == 'G'.code.toByte() -> "image/png"
                    bytes.size > 3 && bytes[0] == 0xff.toByte() && bytes[1] == 0xd8.toByte() && bytes[2] == 0xff.toByte() -> "image/jpeg"
                    else -> fail(context, "invalid_argument", R.string.model_input_format)
                }
                val url = "data:" + mime + ";base64," + Base64.encodeToString(bytes, Base64.NO_WRAP)
                parts.put(JSONObject().put("type", "image_url").put("image_url", JSONObject().put("url", url)))
            } else {
                val content = StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString()
                parts.put(JSONObject().put("type", "text").put("text", path + "\n" + content))
            }
        }
        return parts
    }

    private fun resolve(context: Context, root: Path, path: String): Path {
        if (!Files.isDirectory(root)) fail(context, "attachment_missing", R.string.model_input_directory)
        if (File(path).isAbsolute) fail(context, "invalid_scope", R.string.model_input_relative)
        val base = root.toRealPath()
        val candidate = base.resolve(path).normalize()
        if (!candidate.startsWith(base)) fail(context, "invalid_scope", R.string.model_input_scope)
        if (!Files.isRegularFile(candidate)) fail(context, "attachment_missing", R.string.model_input_missing)
        val file = candidate.toRealPath()
        if (!file.startsWith(base) || !Files.isRegularFile(file)) fail(context, "invalid_scope", R.string.model_input_scope)
        return file
    }

    @JvmStatic @Throws(IOException::class)
    fun read(context: Context, input: InputStream, limit: Int): ByteArray {
        val output = ByteArrayOutputStream()
        val buffer = ByteArray(8192)
        while (true) {
            val size = input.read(buffer)
            if (size == -1) break
            if (size > limit - output.size()) fail(context, "too_large", R.string.model_input_large)
            output.write(buffer, 0, size)
        }
        return output.toByteArray()
    }

    private fun fail(context: Context, code: String, message: Int): Nothing = throw HostError(code, context.getString(message))
}
