package dev.flutterlauncher.contract

import kotlin.math.abs
import kotlin.math.max

/** Suppress faint shadows and isolated pixels. Remove an opaque border only
 * when all four corners agree, so a photograph retains its full bounds. */
object WidgetEdges {
    fun detect(argb: IntArray, w: Int, h: Int): List<Double>? {
        if (w < 2 || h < 2 || argb.size != w*h) return null
        val bg = argb[0]
        fun similar(p: Int) = abs((p ushr 24) - (bg ushr 24)) < 18 &&
            abs((p shr 16 and 255) - (bg shr 16 and 255)) < 18 &&
            abs((p shr 8 and 255) - (bg shr 8 and 255)) < 18 &&
            abs((p and 255) - (bg and 255)) < 18
        val solid = (bg ushr 24) > 220 && similar(argb[w-1]) &&
            similar(argb[argb.size-w]) && similar(argb.last())
        val xs = IntArray(w)
        val ys = IntArray(h)
        for (i in argb.indices) {
            val p = argb[i]
            if ((p ushr 24) < 48 || (solid && similar(p))) continue
            xs[i%w]++
            ys[i/w]++
        }
        val l = xs.indexOfFirst { it >= max(2, h/120) }
        val r = xs.indexOfLast { it >= max(2, h/120) } + 1
        val t = ys.indexOfFirst { it >= max(2, w/120) }
        val b = ys.indexOfLast { it >= max(2, w/120) } + 1
        if (l < 0 || t < 0 || r-l < w*.1 || b-t < h*.1) return null
        return listOf(l.toDouble()/w, t.toDouble()/h, r.toDouble()/w, b.toDouble()/h)
    }
}
