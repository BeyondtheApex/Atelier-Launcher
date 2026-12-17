package dev.flutterlauncher.contract

import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.system.Os
import java.io.IOException
import java.io.InputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.OutputStream

/** A single external document. Only the host opens the provider, and only these bytes cross the IPC. */
object DocumentPipe {
    private const val IDLE_MS = 60_000
    private const val TIME_LIMIT_MS = 600_000L

    fun send(source: InputStream, sink: ParcelFileDescriptor, limit: Int, checkActive: () -> Unit) {
        val fd = sink.fileDescriptor
        DescriptorOptions.setTimeout(sink, true, IDLE_MS)
        val frames = DataOutputStream(object : OutputStream() {
            override fun write(value: Int) = write(byteArrayOf(value.toByte()))
            override fun write(bytes: ByteArray, start: Int, length: Int) {
                var offset = start
                while (offset < start + length) offset += Os.write(fd, bytes, offset, start + length - offset)
            }
        }.buffered(65_536))
        var size = 0L
        val buffer = ByteArray(65_536)
        val deadline = SystemClock.elapsedRealtime() + TIME_LIMIT_MS
        while (true) {
            checkActive()
            val count = source.read(buffer)
            if (count < 0) break
            size += count
            if (size > limit || SystemClock.elapsedRealtime() >= deadline)
                throw IOException("Document transfer exceeded its size or time limit")
            frames.writeInt(count)
            frames.write(buffer, 0, count)
        }
        if (size == 0L) throw IOException("Empty package archive")
        frames.writeInt(0)
        frames.flush()
    }

    fun <T> receive(source: ParcelFileDescriptor, limit: Int = IRunner.MAX_AOT_BYTES, extract: (InputStream) -> T): T {
        DescriptorOptions.setTimeout(source, false, IDLE_MS)
        val deadline = SystemClock.elapsedRealtime() + TIME_LIMIT_MS
        val frames = DataInputStream(ParcelFileDescriptor.AutoCloseInputStream(source).buffered(65_536))
        var size = 0L
        var remaining = 0
        var complete = false
        // The ZIP decoder stops at the central directory. Read to clean EOF before publishing.
        val input = object : InputStream() {
            override fun read(): Int {
                val one = ByteArray(1)
                return if (read(one, 0, 1) >= 0) one[0].toInt() and 255 else -1
            }
            override fun read(buffer: ByteArray, off: Int, len: Int): Int {
                if (len == 0) return 0
                if (SystemClock.elapsedRealtime() >= deadline) throw IOException("Document transfer timed out")
                if (complete) return -1
                if (remaining == 0) {
                    remaining = frames.readInt()
                    if (remaining == 0) {
                        complete = true
                        return -1
                    }
                    if (remaining !in 1..65_536 || size + remaining > limit)
                        throw IOException("Invalid document frame size")
                    size += remaining
                }
                val count = minOf(remaining, len)
                frames.readFully(buffer, off, count)
                remaining -= count
                return count
            }
        }
        return frames.use {
            val result = extract(input)
            val tail = ByteArray(65_536)
            while (input.read(tail) >= 0) { /* Require the completion frame before committing. */ }
            result
        }
    }
}
