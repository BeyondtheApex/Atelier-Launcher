package dev.atelier.launcher

import dev.atelier.launcher.DesktopSetup.Steps
import org.junit.Assert.*
import org.junit.Test

class DesktopSetupTest {
    @Test fun combinedSetupCanStartWithEitherPicker() {
        val both = Steps(wallpaper = true, home = true)
        assertTrue(both.combined)
        assertEquals(both, both.remaining(wallpaperSet = false, homeHeld = false))
        assertEquals(Steps(false, true), both.remaining(wallpaperSet = true, homeHeld = false))
        assertEquals(Steps(true, false), both.remaining(wallpaperSet = false, homeHeld = true))
        assertTrue(both.remaining(wallpaperSet = true, homeHeld = true).complete)
    }

    @Test fun singlePickerNeverAddsTheOtherStep() {
        val paper = Steps(wallpaper = true, home = false)
        val home = Steps(wallpaper = false, home = true)
        assertFalse(paper.combined)
        assertFalse(home.combined)
        assertEquals(paper, paper.remaining(wallpaperSet = false, homeHeld = true))
        assertTrue(paper.remaining(wallpaperSet = true, homeHeld = false).complete)
        assertTrue(home.remaining(wallpaperSet = false, homeHeld = true).complete)
    }
}
