package dev.atelier.launcher

import org.junit.Assert.assertEquals
import org.junit.Test

class DesktopTrimTest {
    @Test fun hidesDoNotSendDartMemoryWarnings() {
        var hides = 0
        val forwarded = mutableListOf<Int>()
        for (level in listOf(5, 10, 15, 20, 20, 21, 40, 60, 80)) {
            routeDesktopTrim(level, hidden = { hides++ }, forward = { forwarded.add(it) })
        }
        assertEquals(2, hides)
        assertEquals(listOf(5, 10, 15, 21, 40, 60, 80), forwarded)
    }
}
