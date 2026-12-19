package dev.flutterlauncher.home

import org.junit.Assert.*
import org.junit.Test
import java.nio.file.Files

class CoverFilesTest {
    @Test fun coversAreScopedAndSeparateFromRecordings() {
        val root = Files.createTempDirectory("covers")
        try {
            val dir = Files.createDirectory(root.resolve("cover"))
            for (name in listOf("01.JPG", "02.mp4", ".hidden.jpg", "note.txt")) Files.createFile(dir.resolve(name))
            Files.createDirectories(dir.resolve("other.jpg"))
            val rows = RenderFiles.list(root, true).getJSONArray("items")
            val names = (0 until rows.length()).map { rows.getJSONObject(it).getString("name") }.toSet()
            assertEquals(setOf("cover/01.JPG", "cover/02.mp4"), names)
            assertEquals(dir.resolve("01.JPG"), RenderFiles.path(root, "cover/01.JPG"))
            assertEquals(0, RenderFiles.list(root).getJSONArray("items").length())
            assertThrows(IllegalArgumentException::class.java) { RenderFiles.path(root, "cover/../other.jpg") }
        } finally { root.toFile().deleteRecursively() }
    }
}
