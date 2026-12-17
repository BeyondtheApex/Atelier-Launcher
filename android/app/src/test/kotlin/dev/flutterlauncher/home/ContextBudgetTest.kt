package dev.flutterlauncher.home

import ai.koog.prompt.dsl.prompt
import ai.koog.prompt.message.MessagePart
import org.junit.Assert.*
import org.junit.Test

class ContextBudgetTest {
    private val tokens = ModelTokens("custom-endpoint")

    @Test fun selectedVocabularyCountsMultilingualTextAndLiteralSpecialTokens() {
        // Published OpenAI cookbook example for cl100k_base and o200k_base.
        val japanese = "お誕生日おめでとう"
        assertEquals(9, ModelTokens("gpt-4").countTokens(japanese))
        assertEquals(9, ModelTokens("gpt-4-0613").countTokens(japanese))
        assertEquals(8, ModelTokens("gpt-4.1").countTokens(japanese))
        assertEquals(8, ModelTokens("gpt-4o").countTokens(japanese))
        assertEquals(8, tokens.countTokens(japanese))
        assertTrue(tokens.countTokens("<|endoftext|>") > 1)
    }

    @Test fun countsToolArgumentsResultIdsAndNestedImages() {
        val data = KoogRuntime.image("data:image/png;base64,AA==")
        fun request(args: String, id: String, withImage: Boolean) = prompt("tool") {
            toolCall(MessagePart.Tool.Call(id, "read", args))
            user { toolResult(MessagePart.Tool.Result(id, "read", buildList {
                add(MessagePart.Text("verified"))
                if (withImage) add(MessagePart.Attachment(data))
            })) }
        }
        val plain = tokens.estimatedTokens(request("{}", "call", false), 0)
        assertEquals(plain + 1024, tokens.estimatedTokens(request("{}", "call", true), 0))
        assertTrue(tokens.estimatedTokens(request("中文".repeat(50), "call", false), 0) > plain)
        assertTrue(tokens.estimatedTokens(request("{}", "call".repeat(80), false), 0) > plain)
    }

    @Test fun supplementsKoogReasoningContentWithSummaryAndEncryptedData() {
        fun size(part: MessagePart.Reasoning) = tokens.estimatedTokens(prompt("reason") { reasoning(part) }, 0)
        val part = MessagePart.Reasoning("intermediate")
        val base = size(part)
        assertTrue(size(part.copy(content = listOf("中".repeat(100)))) > base)
        assertTrue(size(part.copy(summary = listOf("summary"))) > base)
        assertTrue(size(part.copy(encrypted = "opaque")) > base)
    }
    @Test fun sameInputFitsDifferentProfilesDifferently() {
        val history = prompt("turn") { user("abcd".repeat(900)) }
        assertTrue(tokens.needsCompression(ContextBudget(2048, 1024), history, 0))
        assertFalse(tokens.needsCompression(ContextBudget(4096, 1024), history, 0))
        assertTrue(tokens.needsCompression(ContextBudget(4096, 1024), history, 1800))
        assertEquals(800L, ContextBudget(2000, 1000).compressionThreshold())
    }

    @Test fun rejectsInvalidReservations() {
        for ((window, output) in listOf("4096" to "4096", "4" to "5", "4" to "0", "-1" to "1", "?" to "1")) {
            assertThrows(HostError::class.java) { ContextBudget.parse(window, output) }
        }
    }

    @Test fun hugeToolResultFitsSummaryWithBothEndsIntact() {
        val history = prompt("read") {
            system("Inspect the project")
            user { toolResult(MessagePart.Tool.Result("call", "read", "start" + "中😀".repeat(4096) + "end")) }
        }
        val clipped = tokens.fitToolSummary(history, 1000)
        assertTrue(tokens.estimatedTokens(clipped, 0) <= 1000)
        val part = clipped.messages.last().parts.single() as MessagePart.Tool.Result
        assertTrue(part.output.startsWith("start") && part.output.endsWith("end"))
        assertEquals("call", part.id)
        assertEquals(history, tokens.fitToolSummary(history, 50000))
    }

    @Test fun summaryChunksCoverTheEntireTurnWithoutBreakingUnicode() {
        val text = "问题：".repeat(30) + "😀".repeat(20) + "middle" + "详细答复".repeat(50) + "<|endoftext|>"
        for (model in listOf("gpt-4", "custom-endpoint")) {
            val counter = ModelTokens(model)
            val chunks = counter.historyChunks(text, 23).toList()
            assertTrue(chunks.size > 1)
            assertEquals(text, chunks.joinToString(""))
            assertTrue(chunks.all { it.isNotEmpty() && counter.countTokens(it) <= 23 &&
                !it.last().isHighSurrogate() && !it.first().isLowSurrogate() })
        }
    }
}
