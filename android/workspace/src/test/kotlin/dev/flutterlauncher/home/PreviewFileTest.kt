package dev.flutterlauncher.home

import java.nio.file.Files
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class PreviewFileTest {
    @get:Rule val tmp = TemporaryFolder()

    @Test fun replaceAndRestoreBinaryAcrossTextLimit() {
        val root = tmp.newFolder("project").toPath()
        val history = WorkspaceHistory(WorkspaceFiles(root), tmp.newFolder("history").toPath())
        val name = "assets/角色.webp"
        Files.createDirectory(root.resolve("assets"))
        val original = ByteArray(WorkspaceFiles.MAX_BYTES + 1) { it.toByte() }
        val replacement = byteArrayOf(-1, -2, 0, 123)
        val path = Files.write(root.resolve(name), original)
        val revision = history.fileRevision(name)
        val change = history.replaceFile(name, revision, replacement.inputStream())
        assertArrayEquals(replacement, Files.readAllBytes(path))
        assertEquals("revision_conflict", assertThrows(HostError::class.java) {
            history.replaceFile(name, revision, original.inputStream())
        }.code)
        history.restore(change["id"] as String)
        assertArrayEquals(original, Files.readAllBytes(path))
        assertEquals("immutable_package", assertThrows(HostError::class.java) {
            history.replaceFile(".launcher/packages/p/file", revision, replacement.inputStream())
        }.code)
    }
}
