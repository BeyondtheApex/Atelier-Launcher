package dev.flutterlauncher.home

import ai.koog.agents.core.tools.Tool
import ai.koog.agents.core.tools.ToolDescriptor
import ai.koog.agents.core.tools.ToolRegistry
import ai.koog.prompt.executor.clients.openai.base.OpenAICompatibleToolDescriptorSchemaGenerator
import ai.koog.prompt.message.MessagePart
import ai.koog.serialization.JSONSerializer
import ai.koog.serialization.typeToken
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import org.json.JSONObject

internal const val DYNAMIC_TOOL = "dart.invoke"

internal class AgentToolbox(describe: (String) -> Map<String, Any?>, operations: List<String>, invoke: KoogRuntime.ToolCall, projectSelection: Boolean = false) {
    private val parameters = mutableMapOf<String, JsonObject>()
    val schemas = object : OpenAICompatibleToolDescriptorSchemaGenerator() {
        override fun generate(toolDescriptor: ToolDescriptor): JsonObject =
            parameters.getValue(toolDescriptor.name)
    }
    val registry = ToolRegistry.builder().apply {
        for (name in operations) {
            val contract = describe(name)
            val wire = name.replace(".", "__")
            val schema = JSONObject(contract["parameters"] as Map<*, *>)
            if (projectSelection && name != DYNAMIC_TOOL && name !in AgentHostTools.panelTools) schema.getJSONObject("properties").put("targetProject",
                JSONObject().put("type","string").put("description", "Omit for a single project. Otherwise use the exact authorized project ID, never a name or task label."))
            parameters[wire] = Json.parseToJsonElement(schema.toString()).jsonObject
            tool(object : Tool<JSONObject, JSONObject>(typeToken<JSONObject>(), typeToken<JSONObject>(),
                ToolDescriptor(wire, contract["description"] as String)) {
                override fun decodeArgs(rawArgs: ai.koog.serialization.JSONObject, serializer: JSONSerializer) =
                    JSONObject(serializer.encodeJSONElementToString(rawArgs))

                override fun encodeResult(result: JSONObject, serializer: JSONSerializer) =
                    serializer.decodeJSONElementFromString(result.getString("text"))

                override suspend fun execute(args: JSONObject): JSONObject = invoke.execute(name, args)

                override fun encodeResultToString(result: JSONObject, serializer: JSONSerializer): String =
                    result.getString("text")

                override fun encodeResultToParts(result: JSONObject, serializer: JSONSerializer): List<MessagePart.ContentPart> =
                    buildList {
                        add(MessagePart.Text(result.getString("text")))
                        if (result.has("image")) add(MessagePart.Attachment(KoogRuntime.image(result.getString("image"))))
                    }
            })
        }
    }.build()

}
