package dev.flutterlauncher.home

@JvmRecord
data class HapticWaveform(val timings: LongArray, val amplitudes: IntArray, val repeat: Int, val degraded: Boolean) {
    companion object {
        @JvmStatic fun parse(segments: List<Map<String, Any?>>, repeatFrom: Number?, amplitudeControl: Boolean, allowDefault: Boolean): HapticWaveform {
            if (segments.isEmpty() || segments.size > 256) throw HostError("invalid_argument", "波形需要 1–256 段")
            val repeat = repeatFrom?.toLong() ?: -1L
            if (repeat < -1 || repeat >= segments.size) throw HostError("invalid_argument", "循环起点越界")
            val timings = LongArray(segments.size)
            val amplitudes = IntArray(segments.size)
            var total = 0L
            var degraded = false
            var audibleTail = false
            segments.forEachIndexed { index, segment ->
                val ms = (segment["durationMs"] as Number).toLong()
                val strength = (segment["amplitude"] as Number).toLong()
                if (ms < 0 || ms > 60000 - total || strength < -1 || strength > 255)
                    throw HostError("invalid_argument", "幅度须为 -1 或 0–255，一个波形周期最长 60000 毫秒")
                total += ms
                timings[index] = ms
                amplitudes[index] = strength.toInt()
                if (ms > 0 && strength != 0L && index >= repeat) audibleTail = true
                if (ms > 0 && strength > 0 && !amplitudeControl) { degraded = true; amplitudes[index] = -1 }
            }
            if (!audibleTail) throw HostError("invalid_argument", "波形及循环部分至少需要一个有效发振段")
            if (degraded && !allowDefault) throw HostError("unsupported", "振子不支持分段调幅")
            return HapticWaveform(timings, amplitudes, repeat.toInt(), degraded)
        }
    }
}
