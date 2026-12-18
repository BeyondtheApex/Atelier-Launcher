package dev.flutterlauncher.home

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.Rule
import java.nio.file.Files

class AgentUndoRangeTest {
    @get:Rule val tmp = TemporaryFolder()
    private val range = AgentUndoRange().apply { last = 20 }
    private fun start() = JSONObject().put("operation", "files.applyPatch").put("callId", "call")
        .also { range.accept("tool_call", it) }
    private fun result() = start().put("outcome", "ok").put("project", "p")
        .put("resultId", "1234567890000-00000000-0000-0000-0000-000000000000")
        .put("revisions", JSONObject().put("file", "hash"))

    @Test fun editingKeepsOnlyTheSelectedPromptsImages() {
        range.accept("user", AgentAttachments.put(JSONObject(), listOf(AgentAttachment("a"), AgentAttachment("b"))))
        range.accept("user", AgentAttachments.put(JSONObject(), listOf(AgentAttachment("later"))))
        assertEquals(2, range.rounds)
        assertEquals(listOf("a", "b"), range.original.map { it.id })
        assertTrue(range.complete && range.patches.isEmpty())
    }

    @Test fun unfinishedPatchBlocksUndo() {
        start()
        assertFalse(range.complete)
    }

    @Test fun importedEventsAreNotLocalProof() {
        range.accept("tool_result", result())
        assertFalse(range.complete)
    }

    @Test fun distinguishRejectedPatchFromUnknownOutcome() {
        range.accept("tool_result", start().put("outcome", "revision_conflict"))
        assertTrue(range.complete)
        range.accept("tool_result", start().put("outcome", "unavailable"))
        assertFalse(range.complete)
    }

    @Test fun actualRunnerPatchCanBeUndoneThroughJsonBridge() {
        val root = tmp.newFolder("draft").toPath()
        val project = ProjectWorkspace(root, tmp.newFolder("state").toPath())
        fun call(method: String, args: Map<String, Any>): JSONObject {
            val wire = JSONObject(JSONObject(args).toString())
            val reply = WorkspaceCalls.invoke(project, ProjectOperation(method, jsonValue(wire) as Map<*, *>))
            return JSONObject(JSONObject(reply).toString())
        }
        val event = start()
        val patch = call("files.applyPatch", mapOf("_agentReceipt" to "r", "edits" to listOf(
            mapOf("operation" to "write", "path" to "lib/a.dart", "text" to "A", "expectedRevision" to "absent"))))
        range.accept("tool_result", event.put("outcome", "ok").put("project", "p")
            .put("resultId", patch.getString("id")).put("revisions", patch.getJSONObject("revisions")).put("receipt", "r"))
        range.accept("tool_call", JSONObject().put("operation", "ui.script"))
        assertEquals(setOf("ui.script"), range.other)
        assertTrue(range.complete)
        val args = mapOf("receipts" to range.patches.getValue("p"))
        val plan = call("changes.agentUndo", args)
        assertEquals("delete", plan.getJSONObject("actions").getString("lib/a.dart"))
        assertTrue(Files.exists(root.resolve("lib/a.dart")))
        call("changes.agentUndo", args + ("token" to plan.getString("token")))
        assertFalse(Files.exists(root.resolve("lib/a.dart")))
    }
}
