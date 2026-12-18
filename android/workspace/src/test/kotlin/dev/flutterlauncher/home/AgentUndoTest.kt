package dev.flutterlauncher.home

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.nio.file.Files

class AgentUndoTest {
    @get:Rule val tmp = TemporaryFolder()
    private val root by lazy { tmp.newFolder("draft").toPath() }
    private val state by lazy { tmp.newFolder("changes").toPath() }
    private val history by lazy { WorkspaceHistory(WorkspaceFiles(root), state) }

    private fun script(path: String, value: String) = Files.writeString(root.resolve(path), value)
    private fun content(path: String) = Files.readString(root.resolve(path))
    private fun edit(path: String, value: String?): Map<String, String> {
        val rev = WorkspaceFiles.revision(WorkspaceFiles.bytes(root.resolve(path)))
        val item = mutableMapOf("path" to path, "expectedRevision" to rev)
        if (value == null) item["operation"] = "delete"
        else item.putAll(mapOf("operation" to "write", "text" to value))
        return item
    }
    private fun patch(token: String, vararg edits: Map<String, String>, into: String? = null) =
        history.apply(into, edits.toList(), token).getValue("id") as String

    private fun preview(receipts: Map<String, List<String>>) = history.undoAgent(receipts, null)["token"] as String
    private fun undo(receipts: Map<String, List<String>>) = history.undoAgent(receipts, preview(receipts))

    @Test fun multipleTurnsAndDistinctSessionFiles() {
        script("old", "before")
        script("removed", "original")
        val a = patch("1", edit("old", "one"), edit("new", "added"))
        patch("foreign", edit("foreign", "other session"))
        val b = patch("2", edit("old", "two"), edit("removed", null))
        script("generated", "script")
        val range = mapOf(b to listOf("2"), a to listOf("1"))
        val plan = history.undoAgent(range, null)
        assertEquals(mapOf("old" to "revert", "new" to "delete", "removed" to "restore"), plan["actions"])
        assertEquals("two", content("old"))
        history.undoAgent(range, plan.getValue("token") as String)
        assertEquals("before", content("old"))
        assertEquals("original", content("removed"))
        assertFalse(Files.exists(root.resolve("new")))
        assertEquals("other session", content("foreign"))
        assertEquals("script", content("generated"))
        assertEquals(emptyMap<String, String>(), history.undoAgent(range, null)["actions"])
        // Retrying after a lost response must never undo subsequent work.
        script("new", "later work")
        history.undoAgent(range, plan.getValue("token") as String)
        assertEquals("later work", content("new"))
    }

    @Test fun scriptWriteAfterPreviewStopsWholeBatch() {
        val id = patch("t", edit("a", "mine"), edit("z", "mine"))
        val range = mapOf(id to listOf("t"))
        val token = preview(range)
        script("z", "generated")
        assertThrows(HostError::class.java) { history.undoAgent(range, token) }
        assertEquals("mine", content("a"))
        assertEquals("generated", content("z"))
        assertFalse(Files.exists(state.resolve("pending.json")))
    }

    @Test fun otherSessionWritesAndRestoresIdenticalBytes() {
        val a = patch("a", edit("same", "my edit"))
        val b = patch("b", edit("same", "other edit"))
        history.restore(b)
        assertEquals("my edit", content("same"))
        assertThrows(HostError::class.java) { undo(mapOf(a to listOf("a"))) }
    }

    @Test fun interveningSessionCannotBeSkipped() {
        val a = patch("1", edit("file", "mine"))
        patch("foreign", edit("file", "other"))
        val b = patch("2", edit("file", "mine again"))
        assertThrows(HostError::class.java) { undo(mapOf(a to listOf("1"), b to listOf("2"))) }
        undo(mapOf(b to listOf("2")))
        assertEquals("other", content("file"))
    }

    @Test fun sharedCheckpointRequiresAllReceipts() {
        val a = patch("first", edit("x", "x"))
        patch("second", edit("y", "y"), into = a)
        assertThrows(HostError::class.java) { undo(mapOf(a to listOf("second"))) }
        assertThrows(HostError::class.java) { undo(mapOf(a to listOf("first"))) }
        undo(mapOf(a to listOf("first", "second")))
        assertFalse(Files.exists(root.resolve("x")))
        assertFalse(Files.exists(root.resolve("y")))
    }

    @Test fun rollbackCanBeExtendedBackwardsAndMoveIsPaired() {
        val a = patch("first", edit("x", "x"))
        val b = patch("move", edit("x", null) + mapOf("operation" to "move", "destination" to "y"))
        undo(mapOf(b to listOf("move")))
        assertEquals("x", content("x"))
        assertFalse(Files.exists(root.resolve("y")))
        undo(mapOf(a to listOf("first"), b to listOf("move")))
        assertFalse(Files.exists(root.resolve("x")))
    }

    @Test fun rejectsChangedSelectionOrReplacementWorkspace() {
        val a = patch("first", edit("x", "x"))
        val b = patch("second", edit("y", "y"))
        val range = mapOf(a to listOf("first"))
        assertThrows(HostError::class.java) { history.undoAgent(range + (b to listOf("second")), preview(range)) }
        val replacement = tmp.newFolder("otherGeneration").toPath()
        Files.writeString(replacement.resolve("x"), "x")
        val other = WorkspaceHistory(WorkspaceFiles(replacement), state)
        assertThrows(HostError::class.java) { other.undoAgent(range, null) }
        assertEquals("x", content("x"))
    }

    @Test fun corruptBackupCannotTriggerPartialRestore() {
        script("z", "original")
        val id = patch("1", edit("a", "a"), edit("z", "edited"))
        val hash = WorkspaceFiles.revision("original".toByteArray())
        Files.writeString(state.resolve("objects").resolve(hash), "corrupt")
        assertThrows(HostError::class.java) { undo(mapOf(id to listOf("1"))) }
        assertEquals("a", content("a"))
        assertEquals("edited", content("z"))
    }

    @Test fun resumeJournalAfterFirstFileAndBeforeUpdatingRecords() {
        val a = patch("first", edit("x", "x"))
        val b = patch("second", edit("y", "y"))
        val range = mapOf(a to listOf("first"), b to listOf("second"))
        val before = mapOf(a to Files.readAllBytes(state.resolve("records/$a")), b to Files.readAllBytes(state.resolve("records/$b")))
        val journal = state.resolve("pending.json")
        val record = state.resolve("records/$a")
        val blocked = state.resolve("records/$b")
        // A new workspace instance sees the same durable pending writes as after a process exit.
        val interrupted = org.json.JSONObject().put("points", org.json.JSONArray(before.values.map {
            org.json.JSONObject(it.decodeToString()).put("restored", true).put("agentUndone", true)
        })).put("writes", org.json.JSONArray(listOf("x", "y").map {
            org.json.JSONObject().put("path", it).put("before", WorkspaceFiles.revision(it.toByteArray()))
                .put("after", WorkspaceFiles.ABSENT).put("head", "")
        }))
        Files.writeString(journal, interrupted.toString())
        Files.delete(root.resolve("x"))
        WorkspaceHistory(WorkspaceFiles(root), state).recover()
        assertFalse(Files.exists(journal))
        assertFalse(Files.exists(root.resolve("y")))
        for (path in listOf(record, blocked)) assertTrue(org.json.JSONObject(Files.readString(path)).getBoolean("restored"))
        assertEquals(emptyMap<String, String>(), history.undoAgent(range, null)["actions"])
    }
}
