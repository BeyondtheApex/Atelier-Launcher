package dev.flutterlauncher.home

import org.json.JSONObject

internal val rejectedPatches = setOf("revision_conflict", "text_mismatch", "checkpoint_closed",
    "checkpoint_missing", "invalid_argument", "immutable_package")

/** A missing result may mean the runner committed before the host stopped. Fail closed. */
internal class AgentUndoRange {
    var last = 0L
    var rounds = 0
    var original = emptyList<AgentAttachment>()
    val patches = mutableMapOf<String, MutableMap<String, MutableList<String>>>()
    val other = sortedSetOf<String>()
    private val outstanding = mutableSetOf<String>()
    private var uncertain = false
    val complete get() = last > 0 && !uncertain && outstanding.isEmpty()

    fun accept(kind: String, item: JSONObject) {
        if (kind == "user") {
            if (rounds++ == 0) original = AgentAttachments.read(item)
            return
        }
        val op = item.getString("operation")
        if (op != "files.applyPatch") {
            if (op !in ProjectTools.READ_ONLY && op !in AgentHostTools.panelTools &&
                op != "changes.checkpoint") other.add(op)
            return
        }
        val call = item.getString("callId")
        if (kind == "tool_call") {
            if (!outstanding.add(call)) uncertain = true
            return
        }
        if (!outstanding.remove(call)) uncertain = true
        // A rejected edit with a known pre-write error cannot have committed.
        if (item.optString("outcome") in rejectedPatches && !item.has("receipt")) return
        if (item.optString("outcome") != "ok" || !item.has("revisions")) {
            uncertain = true
            return
        }
        if (item.getJSONObject("revisions").length() == 0) return
        val receipt = item.optString("receipt")
        val checkpoint = item.optString("resultId")
        val project = item.optString("project")
        if (receipt.isBlank() || !WorkspaceHistory.validCheckpointId(checkpoint) || project.isBlank()) {
            uncertain = true
            return
        }
        patches.getOrPut(project) { linkedMapOf() }.getOrPut(checkpoint) { mutableListOf() }.add(receipt)
    }
}
