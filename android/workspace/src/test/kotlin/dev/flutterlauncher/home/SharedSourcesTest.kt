package dev.flutterlauncher.home

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID
import org.junit.Assert.*
import org.junit.Test

class SharedSourcesTest {
    private fun project(base: Path): Path {
        val root = base.resolve("projects/${UUID.randomUUID()}/${UUID.randomUUID()}")
        Files.createDirectories(root.resolve("packages"))
        return root
    }

    private fun runTest(test: (Path, Path, Path) -> Unit) {
        val base = Files.createTempDirectory("workspace-links").toRealPath()
        try {
            val a = project(base)
            val b = project(base)
            val shared = SharedSources.target(a, "live")
            Files.createDirectories(shared.resolve("lib"))
            Files.write(shared.resolve("lib/live.dart"), "hello".toByteArray())
            for (root in listOf(a, b)) Files.createSymbolicLink(root.resolve("packages/live"), shared)
            test(a, b, shared)
        } finally { SharedSources.deleteTree(base) }
    }

    @Test fun undoRejectsFilesSharedWithAnotherProject() = runTest { a, b, _ ->
        val path = "packages/live/lib/live.dart"
        val history = WorkspaceHistory(WorkspaceFiles(a), a.parent.resolve("changes"))
        val point = history.apply(null, listOf(mapOf("path" to path, "operation" to "write",
            "expectedRevision" to WorkspaceFiles.revision("hello".toByteArray()), "text" to "shared")), "token")
        assertThrows(HostError::class.java) { history.undoAgent(mapOf(point["id"] as String to listOf("token")), null) }
        assertEquals("shared", Files.readString(b.resolve(path)))
    }

    @Test fun logicalPathAndArchiveHaveSameRevision() = runTest { a, b, shared ->
        val relative = "packages/live/lib/live.dart"
        val path = WorkspaceFiles(a).resolve(relative, false)
        assertEquals(path, SharedSources.contained(a, path))
        val bytes = ByteArrayOutputStream()
        ProjectArchive.write(a, bytes) { true }
        val frozen = Files.createDirectory(shared.parent.resolve("snapshot"))
        ProjectArchive.extract(ByteArrayInputStream(bytes.toByteArray()), frozen)
        val revision = ProjectPackageLock.digest(a)
        assertEquals(revision, ProjectPackageLock.digest(frozen))
        assertFalse(Files.isSymbolicLink(frozen.resolve("packages/live")))
        Files.write(path, "goodbye".toByteArray())
        assertEquals("goodbye", Files.readString(b.resolve(relative)))
        assertEquals("hello", Files.readString(frozen.resolve(relative)))
        assertNotEquals(revision, ProjectPackageLock.digest(b))
        SharedSources.deleteTree(a)
        assertEquals("goodbye", Files.readString(b.resolve(relative)))
    }

    @Test fun rejectNestedAndMisdirectedLinks() = runTest { a, b, shared ->
        val nested = shared.resolve("lib/nested")
        Files.createSymbolicLink(nested, b)
        assertThrows(IOException::class.java) { ProjectPackageLock.digest(a) }
        assertThrows(HostError::class.java) { WorkspaceFiles(a).resolve("packages/live/lib/nested/file", false) }
        Files.delete(nested)
        Files.createSymbolicLink(a.resolve("packages/other"), shared)
        assertThrows(HostError::class.java) { WorkspaceFiles(a).resolve("packages/other/lib/live.dart", false) }
        assertThrows(IOException::class.java) { ProjectArchive.write(a, ByteArrayOutputStream()) { true } }
    }
}
