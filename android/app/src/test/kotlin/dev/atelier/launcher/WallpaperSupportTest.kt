package dev.atelier.launcher

import java.io.IOException
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class WallpaperSupportTest {
    @Test fun oldBuildsAssumeHomeAndRequireLockOptIn() {
        val flags = OutputTargets.wallpaperSupport(JSONObject())
        assertTrue(flags.getBoolean("home"))
        assertFalse(flags.getBoolean("lock"))
        val manifest = JSONObject().put("wallpaperSupport", JSONObject().put("lock", true))
        assertTrue(OutputTargets.wallpaperSupport(manifest).getBoolean("lock"))
        manifest.getJSONObject("wallpaperSupport").put("lock", "true")
        assertThrows(IOException::class.java) { OutputTargets.wallpaperSupport(manifest) }
    }

    @Test fun onlyWarnForKnownMismatches() {
        val homeOnly = PaperPolicy.Support(true, false)
        val shared = PaperPolicy.Placement(true, true, 9, -1)
        assertEquals(R.string.paper_lock_warning, homeOnly.mismatch(shared))
        assertEquals(R.string.paper_lock_warning, homeOnly.mismatch(shared.copy(home = false)))
        assertNull(homeOnly.mismatch(shared.copy(lock = null)))
        assertNull(homeOnly.mismatch(shared.copy(lock = false)))
        assertNull(PaperPolicy.Support(true, true).mismatch(shared))
        val lockOnly = PaperPolicy.Support(false, true)
        assertEquals(R.string.paper_home_warning, lockOnly.mismatch(shared))
        assertTrue(lockOnly.installed(shared.copy(home = false)))
    }
}
