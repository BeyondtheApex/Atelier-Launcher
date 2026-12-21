package dev.flutterlauncher.home

/** Only for opt-in tilt streams. Keep a fixed anchor so slow rotations accumulate. */
internal class MotionGate(private val threshold: Float) {
    private var x = 0f
    private var y = 0f
    private var z = 0f
    private var anchorNs = -1L
    private var lastNs = -1L
    var idle = false
        private set

    fun reset() {
        anchorNs = -1L
        lastNs = -1L
        idle = false
    }

    fun accept(ns: Long, values: List<Double>) = values.size >= 3 &&
        accept(ns, values[0].toFloat(), values[1].toFloat(), values[2].toFloat())

    fun accept(ns: Long, a: Float, b: Float, c: Float): Boolean {
        if (!a.isFinite() || !b.isFinite() || !c.isFinite()) return false
        if (ns < lastNs) reset()
        lastNs = ns
        val dx = a - x
        val dy = b - y
        val dz = c - z
        if (anchorNs < 0 || dx * dx + dy * dy + dz * dz >= threshold * threshold) {
            x = a
            y = b
            z = c
            anchorNs = ns
            idle = false
        } else if (ns - anchorNs >= 650_000_000L) {
            idle = true
        }
        return !idle
    }

    // Keep listening for the first tilt. Never speed up a slower subscription.
    fun periodUs(requested: Int) = if (idle) maxOf(requested, 66_667) else requested
}
