package dev.flutterlauncher.home

import org.junit.Assert.assertEquals
import org.junit.Test

class WorkspaceDiffTest {
    private fun diff(before: String, after: String, size: Int = 128): String = buildString {
        var offset: Int? = 0
        while (offset != null) {
            val (page, next) = WorkspaceDiff.page("sample", before, after, offset, size)
            append(page)
            offset = next
        }
    }

    @Test fun replacementWithSeparateContextAndOneCharacterPages() {
        val original = (1..14).joinToString("\n", postfix = "\n")
        val changed = original.replace("2\n3", "🌱\n3").replace("13\n", "thirteen\n")
        val expected = "--- a/sample\n+++ b/sample\n" +
            "@@ -1,5 +1,5 @@\n 1\n-2\n+🌱\n 3\n 4\n 5\n" +
            "@@ -10,5 +10,5 @@\n 10\n 11\n 12\n-13\n+thirteen\n 14\n"
        assertEquals(expected, diff(original, changed, 1))
    }

    @Test fun insertionDeletionAndUnterminatedLastLine() {
        assertEquals("--- a/sample\n+++ b/sample\n@@ -0,0 +1,1 @@\n+file\n\\ No newline at end of file\n",
            diff("", "file"))
        assertEquals("--- a/sample\n+++ b/sample\n@@ -1,1 +0,0 @@\n-file\n", diff("file\n", ""))
        assertEquals("", diff("same\r\n", "same\r\n"))
    }
}
