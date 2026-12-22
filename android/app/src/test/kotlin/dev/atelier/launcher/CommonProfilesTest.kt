package dev.atelier.launcher

import org.junit.Assert.*
import org.junit.Test

class CommonProfilesTest {
    @Test fun projectAndSharedScopesRemainDistinct() {
        listOf(CommonProfiles.PAPER, CommonProfiles.THEME, CommonProfiles.LIBRARY,
            CommonProfiles.FONTS, "launcher.app-names/v1/self", IconSets.SELECTION)
            .forEach { assertTrue(it, CommonProfiles.shared(it)) }
        listOf("", "launcher.library/v2", "weather", "widget-1")
            .forEach { assertFalse(it, CommonProfiles.shared(it)) }
    }

    @Test fun sharedListsCanExceedDesktopSlotsAndContainFolders() {
        val ids = (1..50).map { "0:app$it/.Main" } + "folder:music"
        CommonProfiles.validate(CommonProfiles.LIBRARY, mapOf(
            "pins" to ids, "dock" to ids.reversed(), "hidden" to emptyList<String>(),
            "folders" to listOf(mapOf("id" to "folder:music", "name" to "Music", "members" to ids.take(5)))
        ))
        assertThrows(HostError::class.java) {
            CommonProfiles.validate(CommonProfiles.LIBRARY, mapOf("drawer" to ids))
        }
        assertThrows(HostError::class.java) {
            CommonProfiles.validate(CommonProfiles.LIBRARY, mapOf("pins" to listOf("x", "x")))
        }
    }

    @Test fun paletteAndFontFieldsUseValuesAndReferences() {
        CommonProfiles.validate(CommonProfiles.THEME, mapOf("mode" to "dark", "seed" to "ab23ef", "style" to "SPRITZ"))
        CommonProfiles.validate(CommonProfiles.THEME, mapOf("mode" to "system", "seed" to "auto"))
        CommonProfiles.validate(CommonProfiles.FONTS, mapOf("body" to "system", "numbers" to "f".repeat(64)))
        assertThrows(HostError::class.java) {
            CommonProfiles.validate(CommonProfiles.THEME, mapOf("seed" to "123"))
        }
        assertThrows(HostError::class.java) {
            CommonProfiles.validate(CommonProfiles.FONTS, mapOf("body" to "/tmp/font.ttf"))
        }
    }

    @Test fun resourceCategoriesCoverCentralLibrariesAndDatabaseJournals() {
        assertEquals(DiskGroup.Media, DiskGroup.forPath("files/wallpapers/abc"))
        assertEquals(DiskGroup.Media, DiskGroup.forPath("files/asset-objects/data"))
        assertEquals(DiskGroup.Fonts, DiskGroup.forPath("files/user-fonts/font"))
        assertEquals(DiskGroup.Source, DiskGroup.forPath("files/projects/a/.git/objects/a"))
        assertEquals(DiskGroup.Database, DiskGroup.forPath("no_backup/agents.sqlite-wal"))
        assertEquals(DiskGroup.Database, DiskGroup.forPath("databases/launcher-profiles.db"))
        assertEquals(DiskGroup.Database, DiskGroup.forPath("files/business-objects/db"))
        assertEquals(DiskGroup.Cache, DiskGroup.forPath("cache/wallpapers/rendered"))
    }
}
