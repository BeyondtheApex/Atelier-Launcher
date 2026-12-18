package dev.flutterlauncher.home

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class AgentPointTimelineTest {
    private fun point(turn: String, id: String) = JSONObject().put("turn", turn).put("point", id)

    @Test fun nextMessageMovesMarkerWithoutChangingTheRetainedTurn() {
        val point = point("a", "1")
        val initial = pointPositions(listOf("a"), listOf(point)).single()
        assertFalse(initial.before)
        assertEquals(0, initial.index)
        val later = pointPositions(listOf("a", "b", "c"), listOf(point)).single()
        assertTrue(later.before)
        assertEquals(1, later.index)
        assertEquals("a", later.point.getString("turn"))
    }

    @Test fun sharedBoundaryAcrossProjectsKeepsDistinctIdentitiesAcrossPages() {
        val turns = (1..95).map { it.toString() }
        val points = listOf(point("80", "A"), point("80", "B"), point("81", "C"))
        assertTrue(pointPositions(turns.take(40), points).isEmpty())
        val positions = pointPositions(turns, points)
        assertEquals(listOf("A", "B"), positions.filter { it.index == 80 }.map { it.point.getString("point") })
        assertEquals(81, positions.last().index)
    }

    @Test fun rewindDoesNotRedirectMissingPointToAnUnrelatedTurn() {
        assertTrue(pointPositions(listOf("first", "restarted"), listOf(point("removed", "id"))).isEmpty())
    }

    @Test fun sharedTimelineCountsAllLaterCheckpointsAndWarnsAboutOtherFiles() {
        val impact = AgentPointImpact("a")
        impact.add("user", "")
        impact.add("tool_result", "a")
        impact.add("tool_result", "b")
        impact.add("tool_result", "b")
        impact.add("chat_point", "c")
        impact.add("chat_point", "a")
        impact.add("directory_changed", "d")
        assertEquals(1, impact.rounds)
        assertEquals(2, impact.points)
        assertEquals(setOf("b", "c", "d"), impact.otherProjects)
    }
}
