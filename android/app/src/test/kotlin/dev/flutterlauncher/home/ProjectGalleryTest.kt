package dev.flutterlauncher.home

import org.junit.Assert.*
import org.junit.Test

class ProjectGalleryTest {
    @Test fun themeAndLocalProjectNamesStayDistinct() {
        val item = ProjectItem("id", "My copy", null, 0, 0, false, emptyList(), emptyList(), null)
        assertEquals("My copy", item.title)
        assertNull(item.subtitle)
        assertNull(item.copy(themeName = "My copy").subtitle)
        val themed = item.copy(themeName = "Spring")
        assertEquals("Spring", themed.title)
        assertEquals("My copy", themed.subtitle)
    }

    @Test fun explicitCoverSurvivesNewRecordings() {
        val recent = RenderItem("demo.mp4", "a", 900, 25)
        val image = RenderItem("cover.png", "a", 50, 25)
        val video = RenderItem("cover.mp4", "a", 100, 25)
        assertEquals(video, listOf(recent, image, video).cover())
        assertEquals(image, listOf(recent, image).cover())
        assertEquals(recent, listOf(image.copy(name = "old.png"), recent).cover())
        assertNull(emptyList<RenderItem>().cover())
    }

    @Test fun markdownWinsOverPlainTextAcrossCaseVariants() {
        assertEquals("Readme.MD", readmeFile(listOf("README", "Readme.MD", "README.txt")))
        assertNull(readmeFile(listOf("docs/README.md", "README.md.bak")))
    }

    @Test fun imagesResolveFromProjectRootOnly() {
        assertEquals("docs/示例 1.png", readmeImagePath("./docs/示例%201.png?raw=true#image"))
        assertEquals("assets/a+b.jpg", readmeImagePath("/assets/a+b.jpg"))
        for (url in listOf("../a.png", "assets/%2e%2e/a.png", "//other/img", "https://other/img",
            "file:///img", "content://example/img", "a%5cb", "a%00b", "a//b")) {
            assertNull(url, readmeImagePath(url))
        }
    }
}
