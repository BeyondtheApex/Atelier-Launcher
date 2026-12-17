package dev.flutterlauncher.contract

import java.io.DataInput
import java.io.DataOutput
import java.io.IOException
import java.io.OutputStream

/** One connected local socket belongs to one frontend, from initial Kernel to the last VM decision. */
object ResidentWire {
    const val ACCEPT = 3
    const val REJECT = 4
    const val LOG = 6
    const val ACK = 7
    const val RELOAD_ERROR = 8
    const val SESSION_ERROR = 9
    const val SEED_REJECTED = 10
    const val WINDOW_DELTA = 12
    const val MAX_DIAGNOSTIC = 65536

    fun message(output: DataOutput, kind: Int, message: String) {
        val bytes = message.take(MAX_DIAGNOSTIC / 4).toByteArray()
        output.writeByte(kind)
        output.writeInt(bytes.size)
        output.write(bytes)
    }

    fun readMessage(input: DataInput): String {
        val size = input.readInt()
        if (size !in 0..MAX_DIAGNOSTIC) throw IOException("Invalid resident diagnostic length")
        return ByteArray(size).also(input::readFully).toString(Charsets.UTF_8)
    }

    fun copy(input: DataInput, output: OutputStream, size: Long) {
        var remaining = size
        val buffer = ByteArray(65536)
        while (remaining > 0) {
            val count = minOf(remaining, buffer.size.toLong()).toInt()
            input.readFully(buffer, 0, count)
            output.write(buffer, 0, count)
            remaining -= count
        }
    }
}
