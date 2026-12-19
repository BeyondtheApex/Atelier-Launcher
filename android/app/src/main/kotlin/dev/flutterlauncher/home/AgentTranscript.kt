package dev.flutterlauncher.home

import android.content.Context
import androidx.compose.runtime.*
import org.json.JSONObject

internal data class AgentTrace(val kind: String, val data: JSONObject)

internal class AgentTranscriptTurn(val id: String) {
    var prompt by mutableStateOf("")
    var photos by mutableStateOf(emptyList<AgentAttachment>())
    var answer by mutableStateOf("")
    var phase by mutableStateOf("")
    var phaseDetail by mutableStateOf("")
    var error by mutableStateOf("")
    var started by mutableLongStateOf(0)
    var updated by mutableLongStateOf(0)
    var requests by mutableIntStateOf(0)
    var calls by mutableIntStateOf(0)
    var total by mutableStateOf<JSONObject?>(null)
    val trace = mutableStateListOf<AgentTrace>()
    val patchProjects = mutableSetOf<String>()
    private val pendingPatches = mutableSetOf<String>()
    private var uncertain = false
    val patchComplete get() = !uncertain && pendingPatches.isEmpty()
    private var final = false
    fun accept(kind: String, data: JSONObject, time: Long) {
        if (kind == "undo_requested") return
        if (kind == "files_undone") return
        if (data.optString("operation") == "files.applyPatch") {
            val call = data.optString("callId")
            if (kind == "tool_call" && !pendingPatches.add(call)) uncertain = true
            if (kind == "tool_result") {
                if (!pendingPatches.remove(call)) uncertain = true
                if (data.optString("outcome") !in rejectedPatches) {
                    if (data.optString("outcome") != "ok" || !data.has("revisions")) uncertain = true
                    else if (data.getJSONObject("revisions").length() > 0) {
                        if (!data.optBoolean("localPatch")) uncertain = true
                        patchProjects.add(data.optString("project"))
                    }
                }
            }
        }
        if (started == 0L) started = time
        updated = time
        phase = if (kind in setOf("request_usage","context_budget","reasoning_summary")) phase else kind
        when (kind) {
            "user" -> { prompt = data.optString("text"); photos = AgentAttachments.read(data) }
            "request", "model_start", "retry", "resumed" -> {
                if (answer.isNotEmpty()) trace.add(AgentTrace("interim", JSONObject().put("detail", answer)))
                answer = ""; final = false; error = ""
                if (kind != "resumed") requests++
                trace.add(AgentTrace(kind,data))
            }
            "answer", "text" -> {
                if (kind == "answer" && !final) { answer = ""; final = true }
                answer += data.optString("text")
            }
            "context_budget" -> Unit
            else -> {
                if (kind == "tool_call") calls++
                if (kind == "compression" || kind == "recovery") phaseDetail = data.optString("detail")
                if (kind in setOf("error","cancelled","interrupted")) error = data.optString("error",kind)
                if (data.has("usage")) total = data.optJSONObject("usage")
                trace.add(AgentTrace(kind,data))
            }
        }
    }
}
internal class AgentContextState {
    var window by mutableLongStateOf(0)
    var reserved by mutableLongStateOf(0)
    var estimate by mutableLongStateOf(-1)
    var input by mutableLongStateOf(-1)
    var output by mutableLongStateOf(-1)
    var total by mutableStateOf<JSONObject?>(null)
    fun reset() { window = 0; reserved = 0; estimate = -1; input = -1; output = -1; total = null }
    fun accept(kind: String, data: JSONObject) {
        when (kind) {
            "user" -> total = null
            "context_budget" -> {
                window = data.optLong("window"); reserved = data.optLong("reserved")
                estimate = data.optLong("estimatedInput",-1); input = -1; output = -1
            }
            "request_usage" -> { input = data.optLong("prompt_tokens",-1); output = data.optLong("completion_tokens",-1) }
        }
        data.optJSONObject("usage")?.let { total = it }
    }
}

internal fun explainAgentError(context: Context, code: String): String {
        val hint = when (code) {
            "output_limit" -> context.getString(R.string.agent_output_limit)
            "context_limit" -> context.getString(R.string.ui_the_input_exceeds_the_model_budget_shorten)
            "provider_context_limit" -> context.getString(R.string.ui_the_service_reported_a_context_overflow_check)
            "http_400", "http_422" -> context.getString(R.string.agent_request_parameters)
            "http_404" -> context.getString(R.string.ui_endpoint_or_model_not_found_check_the)
            "http_401", "http_403" -> context.getString(R.string.ui_access_denied_check_the_key_and_model)
            "http_429" -> context.getString(R.string.ui_rate_limit_or_quota_reached_try_again)
            "http_200", "invalid_response", "protocol_error" ->
                context.getString(R.string.ui_could_not_read_the_response_check_the)
            "profile_changed" -> context.getString(R.string.ui_the_model_configuration_changed_start_a_conversation)
            "interrupted" -> context.getString(R.string.ui_the_app_was_interrupted_resume_to_review)
            "cancelled" -> context.getString(R.string.ui_turn_stopped_completed_actions_are_available_in)
            "timeout", "io_error", "network_error", "stream_interrupted" -> context.getString(R.string.ui_connection_interrupted_output_received_so_far_is)
            "repeated_tool_call", "iteration_limit" ->
                context.getString(R.string.ui_loop_stopped_review_repeated_tool_calls_and)
            "empty_answer" -> context.getString(R.string.ui_the_model_returned_no_reply_check_the)
            else -> context.getString(R.string.ui_task_failed_expand_the_trace_to_review)
        }
    return hint + "  (" + code + ")"
}
