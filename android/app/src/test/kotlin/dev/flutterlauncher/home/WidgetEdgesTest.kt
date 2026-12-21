package dev.flutterlauncher.home

import dev.flutterlauncher.contract.WidgetEdges
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class WidgetEdgesTest {
    @Test fun findsAsymmetricContentAndIgnoresDustAndShadows() {
        for (background in listOf(0, -1)) {
            val pixels = IntArray(100 * 80) { background }
            pixels[101] = 0xff111111.toInt()
            for (y in 5 until 75) for (x in 5 until 93) pixels[y*100+x] = 0x10000000
            for (y in 8 until 60) for (x in 20 until 90) pixels[y*100+x] = 0xff124367.toInt()
            assertEquals(listOf(.2, .1, .9, .75), WidgetEdges.detect(pixels, 100, 80))
        }
    }

    @Test fun emptyOrTinyFramesHaveNoUsableBounds() {
        assertNull(WidgetEdges.detect(IntArray(64), 8, 8))
        assertNull(WidgetEdges.detect(IntArray(64) { -1 }, 8, 8))
        assertNull(WidgetEdges.detect(IntArray(64) { if (it == 4) -1 else 0 }, 8, 8))
    }
}
