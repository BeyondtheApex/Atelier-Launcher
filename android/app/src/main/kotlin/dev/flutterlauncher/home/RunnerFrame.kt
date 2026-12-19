package dev.flutterlauncher.home

import dev.flutterlauncher.contract.trimPreviewCaptures
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.ParcelFileDescriptor
import dev.flutterlauncher.contract.DescriptorOptions
import dev.flutterlauncher.contract.IRunner
import dev.flutterlauncher.contract.IRunnerPreviewVm
import org.json.JSONArray
import org.json.JSONObject
import java.io.DataInputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.util.UUID

/** Only the verified Flutter pixels enter the image cache used by Agent. */
internal object RunnerFrame {
    data class Frame(val bitmap: Bitmap, val width: Int, val height: Int)

    fun read(context: Context, edge: Int, request: (ParcelFileDescriptor) -> Unit): Frame {
        val (client, peer) = ParcelFileDescriptor.createSocketPair()
        DataInputStream(ParcelFileDescriptor.AutoCloseInputStream(client)).use { input ->
            peer.use {
                DescriptorOptions.setTimeout(client, false, 10000)
                request(it)
            }
            val width = input.readInt()
            val height = input.readInt()
            require(width in 1..16384 && height in 1..16384)
            val bytes = ModelInput.read(context, input, 12 * 1024 * 1024)
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
            require(bounds.outMimeType == "image/png" && bounds.outWidth in 1..edge && bounds.outHeight in 1..edge)
            val bitmap = BitmapFactory.decodeByteArray(bytes, 0, bytes.size) ?: throw HostError("surface_unavailable", "截图解码失败")
            return Frame(bitmap, width, height)
        }
    }

    fun receive(context: Context, remote: IRunnerPreviewVm, project: String, session: String, edge: Int,
                status: JSONObject, layer: String): JSONObject {
        val (original, width, height) = read(context, edge) { remote.capture(IRunner.PROTOCOL_VERSION, project, session, edge, it) }
        val layers = try {
            CaptureLayers.attachment(context, project, session, layer, false, minOf(1.0, edge.toDouble() / maxOf(width, height)))
        } catch (failure: Throwable) {
            original.recycle()
            throw failure
        }
        val bitmap = layers?.first ?: original
        if (layers != null) original.recycle()
        try {
                require(bitmap.width <= edge && bitmap.height <= edge)
                val dir = Files.createDirectories(PreviewCapture.directory(context, project).toPath())
                val name = "${UUID.randomUUID()}.png"
                val target = dir.resolve(name)
                val temp = Files.createTempFile(dir, ".capture-", ".tmp")
                try {
                    Files.newOutputStream(temp).use { check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) }
                    Files.move(temp, target, ATOMIC_MOVE)
                    trimPreviewCaptures(dir, target)
                } finally { Files.deleteIfExists(temp) }
                return status.apply {
                    remove("frames")
                    put("capture", name).put("file", target.toString()).put("width", bitmap.width).put("height", bitmap.height)
                    put("surfaceWidth", width).put("surfaceHeight", height).put("surface", "flutter")
                    put("crop", JSONArray(listOf(0, 0, width, height))).put("background", layers?.second ?: "flutter")
                }
        } finally { bitmap.recycle() }
    }
}
