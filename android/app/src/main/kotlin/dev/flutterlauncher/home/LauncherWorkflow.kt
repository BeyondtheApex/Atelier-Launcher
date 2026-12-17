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

/** Commit tool results to the prompt before Koog summarizes it or saves the next execution point. */
internal fun launcherWorkflow(attachment: AttachmentSource.Image? = null, shouldCompress: (Prompt) -> Boolean) = strategy<String,String>("launcher") {
    val first by node<String, Message.Assistant> { task ->
        llm.writeSession {
            appendPrompt { user { text(task); attachment?.let { image(it) } } }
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
