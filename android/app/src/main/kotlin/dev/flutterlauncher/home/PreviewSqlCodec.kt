package dev.flutterlauncher.home

import io.flutter.plugin.common.StandardMessageCodec
import java.nio.ByteBuffer

/** Bound Flutter container allocations before decoding arguments supplied by the other UID. */
internal class PreviewSqlCodec : StandardMessageCodec() {
    private var depth = 0
    private var fields = 0

    override fun readValueOfType(type: Byte, buffer: ByteBuffer): Any? {
        require(++depth <= 8 && ++fields <= 150000)
        try {
            when (type.toInt()) {
                0, 1, 2, 3, 4, 6 -> Unit
                7, 8, 12, 13 -> {
                    val header = buffer.duplicate().order(buffer.order())
                    val count = readSize(header)
                    val limit = when (type.toInt()) {
                        12 -> 512
                        13 -> 32
                        else -> 2 * 1024 * 1024
                    }
                    require(count in 0..minOf(limit, header.remaining()))
                }
                else -> throw IllegalArgumentException("Unsupported SQL argument type")
            }
            return super.readValueOfType(type, buffer)
        } finally { depth-- }
    }
}
