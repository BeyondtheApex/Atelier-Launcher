package dev.flutterlauncher.home

import kotlinx.serialization.json.*
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class AgentPreferencesTest {
    @Test fun chatSelectionSurvivesReloadAndDoesNotOverwriteEarlierChatOrDefaults() {
        val defaults = listOf("files.read", "files.write")
        val old = AgentPreferences()
        val a = old.update("model1", "high", defaults)
        val b = a.update("model2", "", emptyList())
        val saved = AgentPreferences(JSONObject(b.data.toString()))
        assertEquals(0L, old.version)
        assertEquals(2L, saved.version)
        assertEquals("high", saved.effort("model1", "low"))
        assertEquals("", saved.effort("model2", "low"))
        assertEquals("low", saved.effort("model3", "low"))
        assertTrue(saved.selection(defaults).isEmpty())
        assertEquals(defaults, old.selection(defaults))
        assertEquals(defaults, a.selection(emptyList()))
    }

    @Test fun partialGroupSelectsRemainderThenClearsOnlyThatGroup() {
        val tools = listOf("files.read", "files.write", "git.status", "dart:p:provider:x", "dart:q:provider:x")
        val tree = tools.groupBy(::agentToolGroup)
        val group = tree.getValue("files")
        val selected = toggleAgentTools(setOf("files.read", "git.status"), group)
        assertEquals(tools.take(3).toSet(), selected)
        assertEquals(setOf("git.status"), toggleAgentTools(selected, group))
        assertEquals(4, tree.size)
    }

    @Test fun reasoningUsesProtocolShapeAndPreservesRequestFields() {
        val body = Json.parseToJsonElement("""{"tools":[],"reasoning":{"summary":"auto"}}""").jsonObject
        assertSame(body, AgentReasoning.encode(body, true, ""))
        val nested = AgentReasoning.encode(body, true, "high").getValue("reasoning").jsonObject
        assertEquals(JsonPrimitive("high"), nested["effort"])
        assertEquals(JsonPrimitive("auto"), nested["summary"])
        val chat = JsonObject(emptyMap())
        assertEquals(JsonPrimitive("none"), AgentReasoning.encode(chat, false, "none")["reasoning_effort"])
        assertEquals(JsonPrimitive(false), AgentReasoning.encode(chat, false, "thinking_off")["enable_thinking"])
        assertThrows(IllegalArgumentException::class.java) { AgentReasoning.encode(body, false, "unknown") }
    }
}
