package dev.flutterlauncher.home

import ai.koog.agents.core.agent.AIAgent
import ai.koog.agents.core.agent.config.AIAgentConfig
import ai.koog.agents.core.tools.ToolRegistry
import ai.koog.agents.features.eventHandler.feature.handleEvents
import ai.koog.agents.testing.tools.TestBlankTool
import ai.koog.agents.testing.tools.getMockExecutor
import ai.koog.prompt.dsl.prompt
import ai.koog.prompt.llm.LLMCapability
import ai.koog.prompt.llm.LLMProvider
import ai.koog.prompt.llm.LLModel
import ai.koog.prompt.message.MessagePart
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test

class AgentWorkflowTest {
    @Test(timeout = 30000) fun completesLongToolSequenceWithoutManualContinuation() = runBlocking {
        val tool = TestBlankTool("files__read")
        var completed = 0
        val mock = getMockExecutor {
            repeat(100) { page ->
                mockLLMToolCall(tool, TestBlankTool.Args("page-$page")) onCondition { completed == page }
            }
            mockLLMAnswer("All pages read").asDefaultResponse
        }
        val agent = AIAgent(
            promptExecutor = mock,
            strategy = launcherWorkflow { false },
            agentConfig = launcherAgentConfig(prompt("test") {},
                LLModel(LLMProvider.OpenAI, "test", listOf(LLMCapability.Tools))),
            toolRegistry = ToolRegistry.builder().apply { tool(tool) }.build()
        ) {
            handleEvents { onToolCallCompleted { completed++ } }
        }
        assertEquals("All pages read", agent.run("Read 100 pages"))
        assertEquals(100, completed)
    }

    @Test fun sendsEveryImageInOrderWithTheUserPrompt() = runBlocking {
        val photos = listOf("YQ==", "Yg==", "Yw==", "ZA==", "ZQ==", "Zg==").map {
            KoogRuntime.image("data:image/jpeg;base64,$it")
        }
        val received = mutableListOf<MessagePart>()
        val agent = AIAgent(
            promptExecutor = getMockExecutor { mockLLMAnswer("Six images").asDefaultResponse },
            strategy = launcherWorkflow(photos) { false },
            agentConfig = AIAgentConfig(maxAgentIterations = 5, prompt = prompt("test") {},
                model = LLModel(LLMProvider.OpenAI, "test", listOf(LLMCapability.Vision.Image))),
            toolRegistry = ToolRegistry.builder().build()
        ) {
            handleEvents { onLLMCallStarting { received.addAll(it.prompt.messages.last().parts) } }
        }
        assertEquals("Six images", agent.run("Compare"))
        assertEquals(listOf(MessagePart.Text("Compare")) + photos.map { MessagePart.Attachment(it) }, received)
    }

    @Test fun reportsToolFailureToTheNextModelRequest() = runBlocking {
        val lookup = TestBlankTool("preview__current")
        val mock = getMockExecutor {
            mockLLMToolCall(lookup, TestBlankTool.Args("preview_unavailable")) onRequestEquals "Inspect preview"
            mockLLMAnswer("Open a JIT preview first").asDefaultResponse
        }
        val events = mutableListOf<String>()
        val snapshots = ai.koog.agents.snapshot.providers.InMemoryPersistenceStorageProvider()
        val agent = AIAgent(promptExecutor=mock, strategy=launcherWorkflow { false },
            agentConfig=AIAgentConfig(maxAgentIterations=30,prompt=prompt("test") {}, model=LLModel(LLMProvider.OpenAI,"test",listOf(LLMCapability.Tools))),
            toolRegistry=ToolRegistry.builder().apply { tool(lookup) }.build()) {
            install(ai.koog.agents.snapshot.feature.Persistence) { storage=snapshots }
            handleEvents {
                onLLMCallStarting { events.add("request") }
                onToolCallStarting { events.add(it.toolName) }
            }
        }
        assertEquals("Open a JIT preview first",agent.createSession("first").run("Inspect preview"))
        assertEquals(listOf("request","preview__current","request"),events)
        val checkpoint = snapshots.getCheckpoints("first").first { it.graphProperties?.nodePath?.endsWith("record")==true }
        events.clear()
        val result = ai.koog.agents.snapshot.feature.Persistence.runFromCheckpoint(agent,"Inspect preview",checkpoint)
        assertEquals("Open a JIT preview first",result)
        assertEquals(listOf("request"),events)
    }

    @Test fun compressionSeesTheCompletedToolResult() = runBlocking {
        val tool = TestBlankTool("files__read")
        val mock = getMockExecutor {
            mockLLMToolCall(tool, TestBlankTool.Args("revision-verified")) onRequestEquals "Read"
            mockLLMAnswer("Preserved result").asDefaultResponse
        }
        var compressed = false
        val agent = AIAgent(promptExecutor=mock, strategy=launcherWorkflow { prompt ->
            compressed = prompt.messages.last().toString().contains("revision-verified")
            true
        }, agentConfig=AIAgentConfig(maxAgentIterations=20, prompt=prompt("test") {},
            model=LLModel(LLMProvider.OpenAI,"test",listOf(LLMCapability.Tools))),
            toolRegistry=ToolRegistry.builder().apply { tool(tool) }.build())
        assertEquals("Preserved result", agent.run("Read"))
        assertEquals(true,compressed)
    }
}
