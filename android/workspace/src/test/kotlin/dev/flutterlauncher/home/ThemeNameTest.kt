package dev.flutterlauncher.home

import java.nio.file.Files
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class ThemeNameTest {
    @Test fun copyingChangesOnlyProjectName() {
        val root = Files.createTempDirectory("theme").toRealPath()
        try {
            Files.writeString(root.resolve("pubspec.yaml"), "name: example")
            Files.writeString(root.resolve("main.dart"), "void main() {}")
            val doc = JSONObject().put("formatVersion", 1).put("name", "copy").put("entry", "main.dart")
            for (title in listOf(null, "  ", 42, "a\nb", "x".repeat(129), " Spring ")) {
                Files.writeString(root.resolve("launcher.json"), doc.put("themeName", title).toString())
                val summary = DraftSummary.describe(root)
                assertEquals("copy", summary.getString("name"))
                assertEquals(if (title == " Spring ") "Spring" else null, summary.opt("themeName"))
            }
        } finally { SharedSources.deleteTree(root) }
    }
}
