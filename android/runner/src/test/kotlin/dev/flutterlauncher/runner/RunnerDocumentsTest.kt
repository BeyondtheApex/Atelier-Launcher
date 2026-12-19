package dev.flutterlauncher.runner

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.FileNotFoundException
import java.nio.file.Files

class RunnerDocumentsTest {
    @get:Rule val folder = TemporaryFolder()

    @Test fun editMoveAndRemoveFilesWithoutOverwritingNamesakes() {
        val root = folder.root.toPath().toRealPath()
        val notifications = mutableListOf<String>()
        val docs = RunnerDocuments(root) { notifications.add(it.fileName.toString()) }
        val project = docs.createDocument("data", true, "项目 A")
        val target = docs.createDocument("data", true, "renders")
        val source = docs.createDocument(project, false, "sample.dart")
        Files.write(docs.resolve(source), "test".toByteArray())
        val other = docs.createDocument(project, false, "sample.dart")
        assertNotEquals(source, other)
        assertEquals("sample (1).dart", docs.resolve(other).fileName.toString())
        val renamed = docs.renameDocument(source, "demo.dart")
        val moved = docs.moveDocument(renamed, project, target)
        assertTrue(docs.isChildDocument(target, moved))
        assertFalse(docs.isChildDocument(project, moved))
        assertEquals("test", String(Files.readAllBytes(docs.resolve(moved))))
        docs.deleteDocument(project)
        assertFalse(Files.exists(root.resolve("项目 A")))
        assertTrue(Files.exists(docs.resolve(moved)))
        docs.deleteDocument(moved)
        assertTrue(notifications.contains("demo.dart"))
        assertFalse(docs.isChildDocument(target, moved))
    }

    @Test fun subtreeBoundariesAndRootArePreserved() {
        val docs = RunnerDocuments(folder.root.toPath().toRealPath()) {}
        val parent = docs.createDocument("data", true, "project")
        val sibling = docs.createDocument("data", true, "project2")
        val item = docs.createDocument(sibling, false, "file")
        assertFalse(docs.isChildDocument(parent, item))
        assertTrue(docs.isChildDocument("data", item))
        assertThrows(FileNotFoundException::class.java) { docs.deleteDocument("data") }
        assertThrows(FileNotFoundException::class.java) { docs.moveDocument(item, parent, "data") }
        for (name in listOf("..", ".", "/file", "sub/name", "")) {
            assertThrows(FileNotFoundException::class.java) { docs.createDocument(parent, false, name) }
        }
        for (id in listOf("data/project/../project2/file", "data//project2/file", "/project2/file", "data/.")) {
            assertFalse(docs.isChildDocument(parent, id))
            assertThrows(FileNotFoundException::class.java) { docs.resolve(id) }
        }
    }
}
