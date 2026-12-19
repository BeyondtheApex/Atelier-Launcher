package dev.flutterlauncher.home

import android.content.Context
import org.json.JSONObject

internal object AgentHostTools {
    val panelTools = listOf(ReferenceQuery.TOOL, AgentWeb.SEARCH, AgentWeb.FETCH)

    fun describe(context: Context, name: String): Map<String, Any?> {
        if (name in SourceTools.names) return SourceTools.describe(name)
        if (name == AutomationTools.SCRIPT) return AutomationTools.describe(name, allowFile = true)
        if (name in AutomationTools.names) return AutomationTools.describe(name)
        if (name in GitAgentTools.names) return GitAgentTools.describe(name)
        if (name == ReferenceQuery.TOOL) return ReferenceQuery.descriptor
        if (name == AgentWeb.SEARCH || name == AgentWeb.FETCH) return AgentWeb.descriptor(name)
        require(name in HostOperations.get(context).agentTools || name == DYNAMIC_TOOL)
        return if (name == DYNAMIC_TOOL) mapOf("description" to
                "Call an authorized online Dart tool by its listed ID and version. Match its parameter schema.",
                "parameters" to mapOf("type" to "object", "properties" to mapOf("tool" to mapOf("type" to "string"),
                    "version" to mapOf("type" to "string"), "arguments" to mapOf("type" to "object")),
                    "required" to listOf("tool","version","arguments"), "additionalProperties" to false))
                else HostOperations.get(context).describe(name)
    }

    @JvmStatic @JvmOverloads fun invoke(context: Context, project: String, name: String, args: JSONObject, session: String? = null, receipt: String? = null): Any? {
        if (name in SourceTools.names) return SourceTools.invoke(context, project, name, args)
        val contract = HostOperations.get(context).describe(name)
        var outcome = "ok"
        try {
            if (contract["delegatable"] != true) throw HostError("undeclared", context.getString(R.string.agent_err_delegate))
            val values = HostOperations.value(args) as Map<*, *>
            OperationSchema.arguments(contract, values)
            val call = ProjectOperation(name, if (receipt == null) values else values.toMutableMap().apply {
                put("_agentReceipt", receipt)
            })
            val result = ProjectTools.invoke(context, project, call, session?.let { "agent:$it" })
            return OperationSchema.result(contract, result)
        } catch (failure: Exception) {
            outcome = HostError.from(failure).code
            throw failure
        } finally {
            if (contract["audit"] == true) AccessJournal.record(context, project, "agent", name, outcome, null)
        }
    }
}
