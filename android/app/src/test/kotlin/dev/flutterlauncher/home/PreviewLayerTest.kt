package dev.flutterlauncher.home

import dev.flutterlauncher.contract.HiddenLayer
import dev.flutterlauncher.contract.WallpaperSurface
import org.junit.Assert.*
import org.junit.Test

class PreviewLayerTest {
    private val live = WallpaperSurface(true, true, 1440, 2960, 3f, 1)

    @Test fun losingTheHostSurfaceSuspendsEvenAnUnmaskedLayer() {
        for (s in listOf(live.copy(attached = false), live.copy(width = 0), live.copy(height = 0),
                live.copy(requested = false))) {
            assertFalse(s.visible)
            assertEquals(false, s.state()["visible"])
        }
        assertEquals(true, live.state()["visible"])
        assertEquals(false, live.state()["preview"])
        assertEquals(1, live.state()["displayId"])
        assertEquals(true, live.copy(picker = true).state()["preview"])
    }

    @Test fun hidingCanMaskPauseOrDisconnectAndShowRestoresBoth() {
        val hidden = HiddenLayer.entries.map { it.running(false) to it.linked(false) }
        assertEquals(listOf(true to true, false to true, false to false), hidden)
        for (mode in HiddenLayer.entries) {
            assertTrue(mode.running(true))
            assertTrue(mode.linked(true))
        }
    }
}
