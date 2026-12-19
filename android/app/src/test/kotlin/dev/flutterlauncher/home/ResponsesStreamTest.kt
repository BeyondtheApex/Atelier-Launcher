package dev.flutterlauncher.home

import ai.koog.http.client.ktor.KtorKoogHttpClient
import ai.koog.prompt.dsl.prompt
import ai.koog.prompt.executor.clients.openai.OpenAIClientSettings
import ai.koog.prompt.executor.clients.openai.base.OpenAICompatibleToolDescriptorSchemaGenerator
import ai.koog.prompt.executor.clients.openai.OpenAIResponsesParams
import ai.koog.prompt.llm.LLMCapability
import ai.koog.prompt.llm.LLMProvider
import ai.koog.prompt.llm.LLModel
import ai.koog.prompt.message.MessagePart
import ai.koog.prompt.streaming.IncompleteStreamException
import ai.koog.prompt.streaming.StreamFrame
import ai.koog.prompt.streaming.toMessageResponse
import io.ktor.client.HttpClient
import io.ktor.client.engine.android.Android
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.CompletableFuture
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class ResponsesStreamTest {
    // https://api-docs.deepseek.com/zh-cn/api/create-response/
    private val sample = requireNotNull(javaClass.getResource("/deepseek-responses.sse")).readText()

    @Test fun streamsDeepSeekTextAndKeepsTheFinalAnswer() {
        val frames = replay(sample)
        val expected = "Hello! 👋 How can I help you today?"
        assertEquals(expected, frames.filterIsInstance<StreamFrame.TextDelta>().joinToString("") { it.text })
        val answer = frames.filter { it is StreamFrame.CompleteFrame || it is StreamFrame.End }.toMessageResponse()
        assertEquals(expected, answer.parts.filterIsInstance<MessagePart.Text>().single().text)
        assertEquals(18, answer.metaInfo.totalTokensCount)
    }

    @Test fun acceptsPartialUsageWithoutInventingCounts() {
        val partial = sample.replace(Regex("\"usage\":\\{\"input_tokens\":7,.*?\"total_tokens\":18}"), "\"usage\":{\"output_tokens\":11}")
        var counts: Map<String, Long>? = null
        val frames = replay(partial) { counts = it }
        assertEquals(mapOf("completion_tokens" to 11L), counts)
        assertEquals("Hello! 👋 How can I help you today?", frames.filterIsInstance<StreamFrame.TextDelta>().joinToString("") { it.text })
    }

    @Test fun reasoningContentBoundariesDoNotAbortToolCalls() {
        val reasoning = """{"type":"reasoning_text","text":"Checking"}"""
        val reasoningItem = """{"type":"reasoning","id":"r","summary":[],"content":[$reasoning]}"""
        val toolItem = """{"type":"function_call","id":"f","call_id":"c","name":"project__list","arguments":"{}"}"""
        val events = listOf(
            """{"type":"response.content_part.added","content_index":0,"item_id":"r","output_index":0,"sequence_number":0,"part":{"type":"reasoning_text","text":""}}""",
            """{"type":"response.content_part.done","content_index":0,"item_id":"r","output_index":0,"sequence_number":1,"part":$reasoning}""",
            """{"type":"response.output_item.done","output_index":0,"sequence_number":2,"item":$reasoningItem}""",
            """{"type":"response.output_item.done","output_index":1,"sequence_number":3,"item":$toolItem}""",
            """{"type":"response.completed","sequence_number":4,"response":{"id":"resp","created_at":1,"model":"deepseek-flash","output":[$reasoningItem,$toolItem],"parallel_tool_calls":true,"status":"completed","text":{"format":{"type":"text"}}}}"""
        )
        val frames = replay(events.joinToString("") { "data: $it\n\n" })
        val answer = frames.filter { it is StreamFrame.CompleteFrame || it is StreamFrame.End }.toMessageResponse()
        assertEquals(listOf("Checking"), answer.parts.filterIsInstance<MessagePart.Reasoning>().single().content)
        val tool = answer.parts.filterIsInstance<MessagePart.Tool.Call>().single()
        assertEquals("c", tool.id)
        assertEquals("project__list", tool.tool)
        assertEquals("{}", tool.args)
    }

    @Test fun outputLimitIsDistinctFromADroppedConnection() {
        val event = """{"type":"response.incomplete","response":{"status":"incomplete","incomplete_details":{"reason":"max_output_tokens"}}}"""
        val failure = assertThrows(Exception::class.java) {
            replay(sample.substringBefore("event: response.completed") + "data: $event\n\n")
        }
        val incomplete = generateSequence<Throwable>(failure) { it.cause }.filterIsInstance<IncompleteResponse>().first()
        assertEquals("max_output_tokens", incomplete.reason)
    }

    @Test fun partialAnswerStillRequiresCompletion() {
        assertThrows(IncompleteStreamException::class.java) {
            replay(sample.substringBefore("event: response.completed") + "data: [DONE]\n\n")
        }
    }

    @Test fun explicitEffortReachesTheResponsesEndpointAndUsageIsRetained() {
        var usage: Map<String, Long>? = null
        replay(sample.replace(Regex("\"reasoning_tokens\":\\d+"), "\"reasoning_tokens\":3"), "high") { usage = it }
        assertEquals(3L, usage?.get("reasoning_tokens"))
    }

    @Test fun chatCompletionSendsFlatEffortAndReadsReasoningCount() {
        val response = """{"id":"chatcmpl-local","object":"chat.completion","created":123,"model":"deepseek-flash",
            "choices":[{"index":0,"message":{"role":"assistant","content":"Hello"},"finish_reason":"stop"}],
            "usage":{"prompt_tokens":4,"completion_tokens":9,"total_tokens":13,"completion_tokens_details":{"reasoning_tokens":6}}}"""
        var counts: Map<String, Long>? = null
        replay(response, "medium", chat = true) { counts = it }
        assertEquals(6L, counts?.get("reasoning_tokens"))
    }

    private fun replay(wire: String, effort: String = "", chat: Boolean = false,
                       report: (Map<String, Long>) -> Unit = {}): List<StreamFrame> = runBlocking {
        ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { server ->
            val request = CompletableFuture.supplyAsync {
                server.accept().use { socket ->
                    socket.soTimeout = 5000
                    val reader = socket.getInputStream().bufferedReader()
                    val headers = generateSequence { reader.readLine() }.takeWhile { it.isNotEmpty() }.toList()
                    val length = headers.first { it.startsWith("Content-Length:", ignoreCase = true) }
                        .substringAfter(':').trim().toInt()
                    val body = CharArray(length) { reader.read().toChar() }.concatToString()
                    socket.getOutputStream().apply {
                        val contentType = if (chat) "application/json" else "text/event-stream"
                        write("HTTP/1.1 200 OK\r\nContent-Type: $contentType\r\nConnection: close\r\n\r\n".toByteArray())
                        write(wire.toByteArray())
                        flush()
                    }
                    body
                }
            }
            HttpClient(Android).use { base ->
                val settings = OpenAIClientSettings(baseUrl = "http://127.0.0.1:${server.localPort}", responsesAPIPath = "responses")
                launcherOpenAIClient("test", settings, KtorKoogHttpClient.Factory(base), !chat, OpenAICompatibleToolDescriptorSchemaGenerator(), report, effort).use { client ->
                    if (chat) {
                        val model = LLModel(LLMProvider.OpenAI, "deepseek-flash", listOf(LLMCapability.OpenAIEndpoint.Completions, LLMCapability.Completion))
                        val answer = client.execute(prompt("test") { user("Hello") }, model, emptyList())
                        assertEquals("Hello", answer.parts.filterIsInstance<MessagePart.Text>().single().text)
                        val sent = Json.parseToJsonElement(request.get()).jsonObject
                        assertEquals(effort, sent.getValue("reasoning_effort").jsonPrimitive.content)
                        return@runBlocking emptyList<StreamFrame>()
                    }
                    val model = LLModel(LLMProvider.OpenAI, "deepseek-flash", listOf(LLMCapability.OpenAIEndpoint.Responses))
                    val input = prompt("test", params = OpenAIResponsesParams(store = false)) { user("Hello") }
                    client.executeStreaming(input, model, emptyList()).toList().also {
                        val sent = Json.parseToJsonElement(request.get()).jsonObject
                        assertEquals("true", sent["stream"]?.jsonPrimitive?.content)
                        if (effort.isNotEmpty()) assertEquals(effort, sent.getValue("reasoning").jsonObject.getValue("effort").jsonPrimitive.content)
                    }
                }
            }
        }
    }
}
