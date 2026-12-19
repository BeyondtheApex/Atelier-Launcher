package dev.flutterlauncher.home

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.nio.file.Files

class RenderFilesTest {
    @get:Rule val folder = TemporaryFolder()

    @Test fun deleteOnlySelectedRecordingAndImage() {
        val root = folder.root.toPath()
        val video = Files.createFile(Files.createDirectories(root.resolve("renders/videos")).resolve("demo.mp4"))
        val image = Files.createFile(Files.createDirectories(root.resolve("renders/images")).resolve("demo.png"))
        val cover = Files.createFile(Files.createDirectories(root.resolve("cover")).resolve("demo.png"))
        val rows = RenderFiles.list(root).getJSONArray("items")
        for (i in 0 until rows.length()) {
            val row = rows.getJSONObject(i)
            RenderFiles.delete(root, row.getString("name"), row.getLong("modified"), row.getLong("bytes"))
            assertEquals(rows.length() - i - 1, RenderFiles.list(root).getJSONArray("items").length())
        }
        assertFalse(Files.exists(video))
        assertFalse(Files.exists(image))
        assertTrue(Files.exists(cover))
    }

    @Test fun rejectModifiedFilesAndPathsOutsideTheGallery() {
        val root = folder.root.toPath()
        val video = Files.createFile(Files.createDirectories(root.resolve("renders/videos")).resolve("demo.mp4"))
        val original = Files.getLastModifiedTime(video).toMillis()
        Files.write(video, byteArrayOf(1))
        assertThrows(HostError::class.java) { RenderFiles.delete(root, "demo.mp4", original, 0) }
        assertThrows(HostError::class.java) { RenderFiles.delete(root, "demo.mp4", -1, 1) }
        val cover = Files.createFile(Files.createDirectories(root.resolve("cover")).resolve("demo.mp4"))
        for (name in listOf("cover/demo.mp4", "../../cover/demo.mp4")) {
            assertThrows(IllegalArgumentException::class.java) {
                RenderFiles.delete(root, name, Files.getLastModifiedTime(cover).toMillis(), 0)
            }
        }
        assertTrue(Files.exists(cover))
        assertTrue(Files.exists(video))
    }
}
