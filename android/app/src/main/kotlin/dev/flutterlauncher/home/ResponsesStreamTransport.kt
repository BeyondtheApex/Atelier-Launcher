package dev.flutterlauncher.home

import ai.koog.http.client.KoogHttpClient
import ai.koog.prompt.executor.clients.openai.OpenAIClientSettings
import ai.koog.prompt.executor.clients.openai.OpenAILLMClient
import ai.koog.prompt.executor.clients.openai.base.AbstractOpenAILLMClient
import ai.koog.prompt.executor.clients.openai.base.OpenAICompatibleToolDescriptorSchemaGenerator
import kotlin.reflect.KClass
import kotlinx.coroutines.flow.Flow
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.InternalSerializationApi
import kotlinx.serialization.serializer
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

internal class IncompleteResponse(val reason: String?) : RuntimeException()

internal fun launcherOpenAIClient(
    key: String, settings: OpenAIClientSettings, factory: KoogHttpClient.Factory,
    responses: Boolean, schemas: OpenAICompatibleToolDescriptorSchemaGenerator,
    report: (Map<String, Long>) -> Unit = {}, effort: String = ""
): OpenAILLMClient {
    val wrappedFactory = object : KoogHttpClient.Factory {
        override fun create(clientName: String, baseUrl: String, headers: Map<String, String>, queryParameters: Map<String, String>,
                            requestTimeoutMillis: Long, connectTimeoutMillis: Long, socketTimeoutMillis: Long, json: Json): KoogHttpClient {
            val transport = factory.create(clientName, baseUrl, headers, queryParameters, requestTimeoutMillis,
                connectTimeoutMillis, socketTimeoutMillis, json)
            val wire = AgentModelTransport(transport, json, responses, effort, report)
            return if (responses) ResponsesTransport(wire, settings.responsesAPIPath, json, report) else wire
        }
    }
    val transport = AbstractOpenAILLMClient.createConfiguredHttpClient(key, settings, wrappedFactory, "OpenAILLMClient")
    return OpenAILLMClient(settings, transport, toolsConverter = schemas)
}

// Koog serializes the same typed request for streaming and ordinary calls. Extend
// that JSON only for explicit overrides so compatible endpoints retain their defaults.
@OptIn(InternalSerializationApi::class)
private class AgentModelTransport(
    private val client: KoogHttpClient, private val json: Json, private val responses: Boolean,
    private val effort: String, private val report: (Map<String, Long>) -> Unit
) : KoogHttpClient by client {
    private fun <T : Any> body(request: T, type: KClass<T>): String {
        val encoded = if (request is String) json.parseToJsonElement(request)
            else json.encodeToJsonElement(type.serializer(), request)
        return AgentReasoning.encode(encoded.jsonObject, responses, effort).toString()
    }

    private fun record(response: JsonObject) {
        val usage = response["usage"] as? JsonObject ?: return
        AgentReasoning.tokens(usage)?.let { report(mapOf("reasoning_tokens" to it)) }
    }

    override suspend fun <T : Any, R : Any> post(
        path: String, requestBody: T, requestBodyType: KClass<T>, responseType: KClass<R>,
        parameters: Map<String, String>, headers: Map<String, String>
    ): R {
        val result = if (effort.isEmpty())
            client.post(path, requestBody, requestBodyType, JsonObject::class, parameters, headers)
        else client.post(path, body(requestBody, requestBodyType), String::class, JsonObject::class, parameters, headers)
        if (!responses) record(result)
        return when (responseType) {
            JsonObject::class -> responseType.java.cast(result)
            String::class -> responseType.java.cast(result.toString())
            else -> json.decodeFromJsonElement(responseType.serializer(), result)
        }
    }

    override fun <T : Any, R : Any, O : Any> sse(
        path: String, requestBody: T, requestBodyType: KClass<T>, dataFilter: (String?) -> Boolean,
        decodeStreamingResponse: (String) -> R, processStreamingChunk: (R) -> O?,
        parameters: Map<String, String>, headers: Map<String, String>
    ): Flow<O> {
        val decode: (String) -> R = { raw ->
            if (!responses && raw.contains("\"usage\"")) (json.parseToJsonElement(raw) as? JsonObject)?.let(::record)
            decodeStreamingResponse(raw)
        }
        return if (effort.isEmpty()) client.sse(path, requestBody, requestBodyType, dataFilter, decode,
            processStreamingChunk, parameters, headers)
        else client.sse(path, body(requestBody, requestBodyType), String::class, dataFilter, decode,
            processStreamingChunk, parameters, headers)
    }
}

/** Adapts Responses message items to the text completion representation consumed by Koog 1.3.0. */
private class ResponsesTransport(
    private val transport: KoogHttpClient, private val responsesPath: String, private val json: Json,
    private val report: (Map<String, Long>) -> Unit
) : KoogHttpClient by transport {

    // Some compatible endpoints only send aggregate counts. Koog 1.3 requires both
    // breakdown objects when usage is present. Preserve the known counters separately.
    private fun usage(response: JsonObject): JsonObject {
        val usage = response["usage"] as? JsonObject ?: return response
        val counts = buildMap {
            for ((field, key) in listOf("input_tokens" to "prompt_tokens", "output_tokens" to "completion_tokens",
                    "total_tokens" to "total_tokens")) {
                (usage[field] as? JsonPrimitive)?.longOrNull?.takeIf { it >= 0 }?.let { put(key, it) }
            }
        }
        report(AgentReasoning.tokens(usage)?.let { counts + ("reasoning_tokens" to it) } ?: counts)
        val complete = counts.size == 3
                && (usage["input_tokens_details"] as? JsonObject)?.get("cached_tokens")?.let { (it as? JsonPrimitive)?.longOrNull } != null
                && (usage["output_tokens_details"] as? JsonObject)?.get("reasoning_tokens")?.let { (it as? JsonPrimitive)?.longOrNull } != null
        return if (complete) response else JsonObject(response - "usage")
    }

    @OptIn(InternalSerializationApi::class)
    override suspend fun <T : Any, R : Any> post(
        path: String, requestBody: T, requestBodyType: KClass<T>, responseType: KClass<R>,
        parameters: Map<String, String>, headers: Map<String, String>
    ): R {
        if (path != responsesPath)
            return transport.post(path, requestBody, requestBodyType, responseType, parameters, headers)
        val response = transport.post(path, requestBody, requestBodyType, JsonObject::class, parameters, headers)
        if (response["status"]?.jsonPrimitive?.content == "incomplete") incomplete(response)
        return json.decodeFromJsonElement(responseType.serializer(), usage(response))
    }

    override fun <T : Any, R : Any, O : Any> sse(
        path: String, requestBody: T, requestBodyType: KClass<T>, dataFilter: (String?) -> Boolean,
        decodeStreamingResponse: (String) -> R, processStreamingChunk: (R) -> O?,
        parameters: Map<String, String>, headers: Map<String, String>
    ): Flow<O> = transport.sse(
        path, requestBody, requestBodyType, dataFilter, { it },
        { raw -> adapt(raw)?.let(decodeStreamingResponse)?.let(processStreamingChunk) }, parameters, headers
    )

    private fun incomplete(response: JsonObject?): Nothing {
        val details = response?.get("incomplete_details") as? JsonObject
        throw IncompleteResponse((details?.get("reason") as? JsonPrimitive)?.content)
    }

    private fun adapt(raw: String): String? {
        if (raw == "[DONE]") return null // Koog still requires a response.completed event.
        val event = Json.parseToJsonElement(raw).jsonObject
        return when (event["type"]?.jsonPrimitive?.content) {
            // Koog emits no frames for these. An in-progress content part can also be reasoning_text.
            "response.incomplete" -> incomplete(event["response"] as? JsonObject)
            "response.completed" -> {
                val response = event["response"] as? JsonObject ?: return raw
                val normalized = usage(response)
                if (normalized === response) raw else JsonObject(event + ("response" to normalized)).toString()
            }
            "response.content_part.added", "response.content_part.done", "response.output_item.added" -> null
            "response.output_item.done" -> {
                val item = event["item"] as? JsonObject ?: return raw
                if (item["type"]?.jsonPrimitive?.content != "message") return raw
                val text = StringBuilder()
                for (part in item.getValue("content").jsonArray) {
                    val content = part.jsonObject
                    when (content.getValue("type").jsonPrimitive.content) {
                        "output_text" -> text.append(content.getValue("text").jsonPrimitive.content)
                        "refusal" -> text.append(content.getValue("refusal").jsonPrimitive.content)
                        else -> return raw
                    }
                }
                JsonObject(event + ("item" to JsonPrimitive(text.toString()))).toString()
            }
            else -> raw
        }
    }
}
