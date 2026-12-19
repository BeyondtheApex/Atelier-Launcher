package dev.flutterlauncher.home

import kotlinx.serialization.json.*
import org.json.JSONArray
import org.json.JSONObject

internal object AgentReasoning {
    val options = listOf("", "none", "minimal", "low", "medium", "high", "xhigh", "thinking_on", "thinking_off")

    fun encode(request: JsonObject, responses: Boolean, effort: String): JsonObject {
        require(effort in options)
        if (effort.isEmpty()) return request
        val field = when {
            effort.startsWith("thinking_") -> "enable_thinking" to JsonPrimitive(effort == "thinking_on")
            responses -> {
                val reasoning = request["reasoning"] as? JsonObject ?: JsonObject(emptyMap())
                "reasoning" to JsonObject(reasoning + ("effort" to JsonPrimitive(effort)))
            }
            else -> "reasoning_effort" to JsonPrimitive(effort)
        }
        return JsonObject(request + field)
    }

    fun tokens(usage: JsonObject): Long? {
        val details = usage["output_tokens_details"] ?: usage["completion_tokens_details"]
        return ((details as? JsonObject)?.get("reasoning_tokens") as? JsonPrimitive)?.longOrNull?.takeIf { it >= 0 }
    }
}

// Only the active subset is exposed to the tool dispatcher. Keep the selection when
// temporarily switching to a model without function calling.
internal class AgentPreferences(val data: JSONObject = JSONObject()) {
    val version get() = data.optLong("version")
    fun effort(id: String, fallback: String) = data.optJSONObject("efforts")?.optString(id, fallback) ?: fallback
    fun selection(active: List<String>) = data.optJSONArray("selected")?.let { AgentStore.strings(it) } ?: active

    fun update(id: String, effort: String, selected: List<String>): AgentPreferences {
        require(effort in AgentReasoning.options)
        val copy = JSONObject(data.toString())
        val efforts = copy.optJSONObject("efforts") ?: JSONObject()
        return AgentPreferences(copy.put("version", version + 1).put("efforts", efforts.put(id, effort))
            .put("selected", JSONArray(selected)))
    }
}

internal fun agentToolGroup(id: String): String =
    if (id.startsWith("dart:")) id.substringBeforeLast(':') else id.substringBefore('.')

internal fun toggleAgentTools(current: Set<String>, group: Collection<String>): Set<String> =
    if (current.containsAll(group)) current - group.toSet() else current + group
