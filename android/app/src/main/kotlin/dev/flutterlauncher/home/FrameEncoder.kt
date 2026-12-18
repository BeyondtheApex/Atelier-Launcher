package dev.flutterlauncher.home

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaMuxer
import android.os.SystemClock
import java.io.File

/** One output sample per input frame. Timestamps depend only on the playback rate. */
internal class FrameEncoder(private val file: File, private val codec: String, private val fps: Int,
                            private val bitrate: Int, private val background: Int) : AutoCloseable {
    private var encoder: MediaCodec? = null
    private var mux: MediaMuxer? = null
    private var track = -1
    private var width = 0
    private var height = 0
    private val info = MediaCodec.BufferInfo()
    private var samples = 0
    val name get() = encoder!!.name

    private fun start(w: Int, h: Int) {
        width = w
        height = h
        val mime = when (codec) { "av1" -> "video/av01"; "hevc" -> "video/hevc"; else -> "video/avc" }
        val format = MediaFormat.createVideoFormat(mime, width, height).apply {
            setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible)
            setInteger(MediaFormat.KEY_FRAME_RATE, fps)
            setInteger(MediaFormat.KEY_BIT_RATE, bitrate)
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
            setInteger(MediaFormat.KEY_COLOR_STANDARD, MediaFormat.COLOR_STANDARD_BT601_NTSC)
            setInteger(MediaFormat.KEY_COLOR_RANGE, MediaFormat.COLOR_RANGE_LIMITED)
        }
        val candidates = android.media.MediaCodecList(android.media.MediaCodecList.REGULAR_CODECS).codecInfos
            .filter { it.isEncoder && mime in it.supportedTypes }
            .sortedByDescending { if (android.os.Build.VERSION.SDK_INT >= 29) it.isHardwareAccelerated
                else !it.name.startsWith("OMX.google.") && !it.name.startsWith("c2.android.") }
        for (candidate in candidates) {
            val enc = runCatching { MediaCodec.createByCodecName(candidate.name) }.getOrNull() ?: continue
            try {
                enc.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                enc.start()
                encoder = enc
                break
            } catch (_: Exception) { enc.release() }
        }
        check(encoder != null) { "No compatible $codec encoder at ${width}x$height" }
        mux = MediaMuxer(file.path, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
    }

    private fun drain(wait: Boolean) {
        val enc = checkNotNull(encoder)
        val out = checkNotNull(mux)
        val end = SystemClock.elapsedRealtime() + 15000
        while (true) {
            check(SystemClock.elapsedRealtime() < end) { "Encoder output timeout" }
            when (val slot = enc.dequeueOutputBuffer(info, if (wait) 20000 else 0)) {
                MediaCodec.INFO_TRY_AGAIN_LATER -> if (!wait) return
                MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                    track = out.addTrack(enc.outputFormat)
                    out.start()
                }
                else -> if (slot >= 0) {
                    try {
                        if (info.size > 0 && info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0) {
                            out.writeSampleData(track, checkNotNull(enc.getOutputBuffer(slot)), info)
                            samples++
                        }
                    } finally { enc.releaseOutputBuffer(slot, false) }
                    if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) return
                }
            }
        }
    }

    private fun next(): Int {
        val end = SystemClock.elapsedRealtime() + 15000
        while (SystemClock.elapsedRealtime() < end) {
            drain(false)
            val slot = encoder!!.dequeueInputBuffer(10000)
            if (slot >= 0) return slot
        }
        error("Encoder input timeout")
    }

    fun write(frame: Int, rgba: ByteArray, w: Int, h: Int) {
        if (encoder == null) start(w and -2, h and -2)
        require((w and -2) == width && (h and -2) == height) { "Frame dimensions changed" }
        val enc = encoder!!
        val slot = next()
        val planes = checkNotNull(enc.getInputImage(slot)).planes
        val y = planes[0].buffer
        val u = planes[1].buffer
        val v = planes[2].buffer
        val yr = planes[0].rowStride
        val ur = planes[1].rowStride
        val vr = planes[2].rowStride
        val us = planes[1].pixelStride
        val vs = planes[2].pixelStride
        val red = background shr 16 and 255
        val green = background shr 8 and 255
        val blue = background and 255
        for (row in 0 until height step 2) {
            for (col in 0 until width step 2) {
                var rs = 0
                var gs = 0
                var bs = 0
                for (dy in 0..1) for (dx in 0..1) {
                    val i = ((row + dy) * w + col + dx) * 4
                    val alpha = 255 - (rgba[i + 3].toInt() and 255)
                    val r = (rgba[i].toInt() and 255) + red * alpha / 255
                    val g = (rgba[i + 1].toInt() and 255) + green * alpha / 255
                    val b = (rgba[i + 2].toInt() and 255) + blue * alpha / 255
                    rs += r
                    gs += g
                    bs += b
                    y.put((row + dy) * yr + col + dx, (16 + ((66*r + 129*g + 25*b + 128) shr 8)).toByte())
                }
                u.put(row/2 * ur + col/2 * us, (128 + ((-38*rs - 74*gs + 112*bs + 512) shr 10)).toByte())
                v.put(row/2 * vr + col/2 * vs, (128 + ((112*rs - 94*gs - 18*bs + 512) shr 10)).toByte())
            }
        }
        enc.queueInputBuffer(slot, 0, width*height*3/2, frame * 1000000L / fps, 0)
    }

    fun finish(count: Int) {
        encoder!!.queueInputBuffer(next(), 0, 0, count * 1000000L / fps, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
        drain(true)
        check(samples == count) { "Expected $count samples, got $samples" }
        mux!!.stop()
    }

    override fun close() {
        try { encoder?.release() } finally { mux?.release() }
    }
}
