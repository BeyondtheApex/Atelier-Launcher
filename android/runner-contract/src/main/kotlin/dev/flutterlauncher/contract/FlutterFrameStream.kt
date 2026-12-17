package dev.flutterlauncher.contract

import android.graphics.Bitmap
import android.os.Handler
import android.os.Looper
import java.io.DataOutputStream
import java.io.OutputStream
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import kotlin.math.roundToInt

/** The stream carries only renderer pixels, with alpha and the original viewport size. */
fun writeFlutterFrame(output: OutputStream, edge: Int, capture: () -> Bitmap?) {
    require(edge in 128..1600)
    val pending = CompletableFuture<Bitmap?>()
    Handler(Looper.getMainLooper()).post {
        if (!pending.isCancelled) {
            try {
                val bitmap = capture()
                if (!pending.complete(bitmap)) bitmap?.recycle()
            } catch (failure: RuntimeException) {
                pending.completeExceptionally(failure)
            }
        }
    }
    val original = try {
        pending.get(8, TimeUnit.SECONDS)
    } catch (failure: Exception) {
        if (!pending.cancel(false)) pending.thenAccept { it?.recycle() }
        throw failure
    } ?: return
    try {
        val scale = minOf(1.0, edge.toDouble() / maxOf(original.width, original.height))
        val bitmap = Bitmap.createScaledBitmap(original, (original.width * scale).roundToInt().coerceAtLeast(1),
            (original.height * scale).roundToInt().coerceAtLeast(1), true)
        try {
            val stream = DataOutputStream(output)
            stream.writeInt(original.width)
            stream.writeInt(original.height)
            check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, stream))
        } finally {
            if (bitmap !== original) bitmap.recycle()
        }
    } finally {
        original.recycle()
    }
}
