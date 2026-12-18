package dev.flutterlauncher.home

import org.json.JSONObject

// A checkpoint records the completed turn, never the first turn that will be discarded.
internal data class AgentPointPosition(val point: JSONObject, val index: Int, val before: Boolean)

internal fun pointPositions(order: List<String>, points: List<JSONObject>): List<AgentPointPosition> {
    if (points.isEmpty()) return emptyList()
    val indices = order.withIndex().associate { it.value to it.index }
    return points.mapNotNull { point ->
        val kept = indices[point.getString("turn")] ?: return@mapNotNull null
        val before = kept < order.lastIndex
        AgentPointPosition(point, if (before) kept + 1 else kept, before)
    }
}

internal class AgentPointImpact(private val target: String) {
    var rounds = 0
        private set
    var points = 0
        private set
    val otherProjects = linkedSetOf<String>()

    fun add(kind: String, project: String) {
        when (kind) {
            "user" -> rounds++
            "chat_point" -> points++
            "tool_result", "directory_changed" -> Unit
            else -> return
        }
        if (project.isNotBlank() && project != target) otherProjects.add(project)
    }
}
