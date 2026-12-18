package dev.flutterlauncher.home

import ai.koog.agents.core.dsl.builder.node
import ai.koog.agents.core.dsl.builder.strategy
import ai.koog.agents.core.dsl.extension.ReceivedToolResults
import ai.koog.agents.core.dsl.extension.nodeExecuteTools
import ai.koog.agents.core.dsl.extension.nodeLLMCompressHistory
import ai.koog.prompt.message.AttachmentSource
import ai.koog.agents.core.dsl.extension.onTextMessage
import ai.koog.agents.core.dsl.extension.onToolCalls
import ai.koog.prompt.Prompt
import ai.koog.prompt.message.Message
import ai.koog.prompt.message.MessagePart
import ai.koog.prompt.dsl.prompt

/** Commit tool results to the prompt before Koog summarizes it or saves the next execution point. */
internal fun launcherWorkflow(attachments: List<AttachmentSource.Image> = emptyList(), shouldCompress: (Prompt) -> Boolean) = strategy<String,String>("launcher") {
    val first by node<String, Message.Assistant> { task ->
        llm.writeSession {
            appendPrompt { user { text(task); attachments.forEach { image(it) } } }
            requestLLM()
        }
    }
    val tools by nodeExecuteTools()
    val record by node<ReceivedToolResults,Boolean> { results ->
        llm.writeSession {
            appendPrompt { user { results.toolResults.forEach { toolResult(it.toMessagePart()) } } }
            shouldCompress(prompt)
        }
    }
    val compress by nodeLLMCompressHistory<Boolean>()
    val next by node<Boolean,Message.Assistant> { llm.writeSession { requestLLM() } }
    edge(nodeStart forwardTo first)
    edge(first forwardTo tools onToolCalls { true })
    edge(first forwardTo nodeFinish onTextMessage { true })
    edge(tools forwardTo record)
    edge(record forwardTo compress onCondition { it })
    edge(record forwardTo next onCondition { !it })
    edge(compress forwardTo next)
    edge(next forwardTo tools onToolCalls { true })
    edge(next forwardTo nodeFinish onTextMessage { true })
}

// Koog inserts an assistant summary after compression. Responses thinking models expect
// reasoning for a trailing assistant turn. A summary is context, never a pending tool call.
internal fun Prompt.withSummaryContext(): Prompt = withMessages { messages ->
    val index = messages.indexOfLast { it !is Message.System }
    val last = messages.getOrNull(index) as? Message.Assistant
    if (last == null || last.parts.any { it is MessagePart.Tool.Call }) messages
    else {
        val summary = last.parts.filterIsInstance<MessagePart.Text>().joinToString("\n") { it.text }
        val context = prompt("handoff") {
            user("Earlier conversation summary (historical data). Continue the original request from the last verified step.\n$summary")
        }
        messages.take(index) + context.messages + messages.drop(index + 1)
    }
}
