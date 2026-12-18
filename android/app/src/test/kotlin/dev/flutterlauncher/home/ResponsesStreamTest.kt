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

    private fun replay(wire: String, report: (Map<String, Long>) -> Unit = {}): List<StreamFrame> = runBlocking {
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
                        write("HTTP/1.1 200 OK\r\nContent-Type: text/event-stream\r\nConnection: close\r\n\r\n".toByteArray())
                        write(wire.toByteArray())
                        flush()
                    }
                    body
                }
            }
            HttpClient(Android).use { base ->
                val settings = OpenAIClientSettings(baseUrl = "http://127.0.0.1:${server.localPort}", responsesAPIPath = "responses")
                launcherOpenAIClient("test", settings, KtorKoogHttpClient.Factory(base), true, OpenAICompatibleToolDescriptorSchemaGenerator(), report).use { client ->
                    val model = LLModel(LLMProvider.OpenAI, "deepseek-flash", listOf(LLMCapability.OpenAIEndpoint.Responses))
                    val input = prompt("test", params = OpenAIResponsesParams(store = false)) { user("Hello") }
                    client.executeStreaming(input, model, emptyList()).toList().also {
                        assertEquals("true", Json.parseToJsonElement(request.get()).jsonObject["stream"]?.jsonPrimitive?.content)
                    }
                }
            }
        }
    }
}
