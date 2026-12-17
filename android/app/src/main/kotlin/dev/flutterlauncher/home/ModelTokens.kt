package dev.flutterlauncher.home

import ai.koog.agents.core.tools.ToolDescriptor
import ai.koog.prompt.Prompt
import ai.koog.prompt.executor.clients.openai.base.OpenAICompatibleToolDescriptorSchemaGenerator
import ai.koog.prompt.message.Message
import ai.koog.prompt.message.MessagePart
import ai.koog.prompt.tokenizer.OnDemandTokenizer
import ai.koog.prompt.tokenizer.Tokenizer
import com.knuddels.jtokkit.Encodings
import com.knuddels.jtokkit.api.EncodingType
import com.knuddels.jtokkit.api.ModelType

/** Koog selects each message's textual content. JTokkit supplies an offline BPE vocabulary. */
internal class ModelTokens(model: String) : Tokenizer {
    // Exact table entries and their dated snapshots only. JTokkit's prefix lookup would
    // apply the older gpt-4 vocabulary to distinct families such as gpt-4.1.
    private val encoding = registry.getEncoding(ModelType.fromName(model.replace(snapshotSuffix, ""))
        .map { it.encodingType }.orElse(EncodingType.O200K_BASE))
    private val messages = OnDemandTokenizer(this)

    override fun countTokens(text: String): Int = encoding.countTokensOrdinary(text)

    fun toolTokens(tools: List<ToolDescriptor>, schemas: OpenAICompatibleToolDescriptorSchemaGenerator) =
        tools.sumOf { 12L + countTokens(it.name) + countTokens(it.description) + countTokens(schemas.generate(it).toString()) }

    // Koog counts text, reasoning content, call arguments and tool outputs. Supplement only the
    // fields its PromptTokenizer omits. Keep this exhaustive when upgrading Koog.
    private fun extraTokens(part: MessagePart): Long = when (part) {
        is MessagePart.Text -> 0
        is MessagePart.Attachment -> 1024L
        is MessagePart.Tool.Call -> 8L + countTokens(part.tool) + countTokens(part.id.orEmpty())
        is MessagePart.Tool.Result -> 8L + countTokens(part.tool) + countTokens(part.id.orEmpty()) +
            part.parts.sumOf(::extraTokens)
        is MessagePart.Reasoning -> countTokens(part.id.orEmpty()).toLong() + countTokens(part.encrypted.orEmpty()) +
            part.summary.orEmpty().sumOf { countTokens(it).toLong() }
    }

    fun messageTokens(message: Message) = 8L + messages.tokenCountFor(message) + message.parts.sumOf(::extraTokens)

    fun historyChunks(text: String, limit: Int): Sequence<String> = sequence {
        var start = 0
        while (start < text.length) {
            val tail = text.substring(start)
            val size = encoding.encodeOrdinary(tail, limit).lastProcessedCharacterIndex + 1
            if (size <= 0) throw HostError("context_limit", "剩余空间不足以整理历史，请调整模型配置")
            yield(tail.substring(0, size))
            start += size
        }
    }

    fun estimatedTokens(prompt: Prompt, schemaTokens: Long) = 8 + schemaTokens + prompt.messages.sumOf(::messageTokens)

    fun needsCompression(budget: ContextBudget, prompt: Prompt, schemaTokens: Long): Boolean {
        val lastAnswer = prompt.messages.indexOfLast { it is Message.Assistant }
        val sinceAnswer = prompt.messages.drop(lastAnswer + 1).sumOf(::messageTokens)
        return maxOf(estimatedTokens(prompt, schemaTokens), prompt.latestTokenUsage + sinceAnswer) >= budget.compressionThreshold()
    }

    /** Keep head and tail without splitting Unicode characters. Check the joined excerpt with the same encoder. */
    fun excerpt(text: String, limit: Long): String {
        if (countTokens(text) <= limit) return text
        val gap = "\n[…]\n"
        if (countTokens(gap) > limit) return if (countTokens("…") <= limit) "…" else ""
        var best = gap
        var low = 1
        var high = text.codePointCount(0, text.length)
        while (low <= high) {
            val keep = low + (high - low) / 2
            val left = text.offsetByCodePoints(0, keep / 2)
            val right = text.offsetByCodePoints(text.length, -(keep - keep / 2))
            val candidate = text.substring(0, left) + gap + text.substring(right)
            if (countTokens(candidate) <= limit) {
                best = candidate
                low = keep + 1
            } else high = keep - 1
        }
        return best
    }

    /** A large tool read can cross the threshold in one step. Bound tool excerpts for the summary call. */
    fun fitToolSummary(prompt: Prompt, limit: Long): Prompt {
        if (estimatedTokens(prompt, 0) <= limit) return prompt
        fun excerptTools(perResult: Long) = prompt.withMessages { messages -> messages.map { message ->
            if (message !is Message.User) message else message.copy(parts = message.parts.map { part ->
                if (part !is MessagePart.Tool.Result) part else {
                    val text = part.parts.joinToString("\n") { if (it is MessagePart.Text) it.text else "[image]" }
                    part.copy(parts = listOf(MessagePart.Text(excerpt(text, perResult))))
                }
            })
        } }
        val results = prompt.messages.sumOf { m -> m.parts.count { it is MessagePart.Tool.Result } }
        if (results == 0) return prompt
        val remaining = (limit - estimatedTokens(excerptTools(0), 0)).coerceAtLeast(0)
        return excerptTools(remaining / results)
    }

    private companion object {
        val registry = Encodings.newLazyEncodingRegistry()
        val snapshotSuffix = Regex("-(?:[0-9]{4}-[0-9]{2}-[0-9]{2}|[0-9]{4})$")
    }
}
