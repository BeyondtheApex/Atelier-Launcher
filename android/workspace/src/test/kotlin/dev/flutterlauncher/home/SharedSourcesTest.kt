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
            Files.writeString(shared.resolve("pubspec.yaml"), "name: live\n")
            for (root in listOf(a, b)) Files.writeString(root.resolve("pubspec.yaml"), "name: demo\ndependencies:\n  live:\n    path: packages/live\n")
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

    @Test fun editingAndCompilationAreIndependent() = runTest { root, _, source ->
        Files.writeString(source.resolve("pubspec.yaml"), "name: live\n")
        Files.writeString(root.resolve("pubspec.yaml"), "name: demo\n")
        val edit = mapOf("path" to "packages/live/lib/live.dart")
        SharedSources.requireLinkedEdits(WorkspaceFiles(root), listOf(edit))
        assertThrows(HostError::class.java) { SharedSources.requireLinkedEdits(WorkspaceFiles(root), listOf(edit + ("destination" to "pubspec.yaml"))) }
        val untouched = ProjectPackageLock.digest(root)
        Files.writeString(source.resolve("lib/live.dart"), "new")
        assertEquals(untouched, ProjectPackageLock.digest(root))
        Files.writeString(root.resolve("pubspec.yaml"), "name: demo\ndependencies:\n  live:\n    path: packages/live\n")
        val compiled = ProjectPackageLock.digest(root)
        Files.delete(root.resolve("packages/live"))
        assertEquals(compiled, ProjectPackageLock.digest(root))
        assertThrows(HostError::class.java) { SharedSources.requireLinkedEdits(WorkspaceFiles(root), listOf(edit)) }
        Files.writeString(source.resolve("lib/live.dart"), "newer")
        assertNotEquals(compiled, ProjectPackageLock.digest(root))
        assertFalse(Files.exists(root.resolve("packages/live")))
    }

    @Test fun logicalPathAndArchiveHaveSameRevision() = runTest { a, b, shared ->
        Files.writeString(a.resolve("pubspec.yaml"), "name: demo\ndependencies:\n  live:\n    path: packages/live\n")
        Files.writeString(shared.resolve("pubspec.yaml"), "name: live\n")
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

    @Test fun builtinOnlyAcceptsEditsWithinUserLinks() {
        val base = Files.createTempDirectory("builtin").toRealPath()
        try {
            val root = Files.createDirectories(base.resolve("cache/builtin-source-42"))
            val files = WorkspaceFiles(root)
            val lib = Files.createDirectories(base.resolve("files/shared-dart/scripts/lib"))
            Files.createDirectories(root.resolve("packages/launcher_sdk"))
            Files.createSymbolicLink(root.resolve("packages/scripts"), lib.parent)
            fun edit(path: String) = SharedSources.requireLinkedEdits(files, listOf(mapOf("path" to path)))
            edit("packages/scripts/lib/a.dart")
            for (path in listOf("pubspec.yaml", "lib/a.dart", "packages/launcher_sdk/lib/a.dart", "packages/scripts", "packages/other/a.dart"))
                assertThrows(HostError::class.java) { edit(path) }
            SharedSources.deleteTree(root)
            assertTrue(Files.isDirectory(lib))
        } finally { SharedSources.deleteTree(base) }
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
