package dev.flutterlauncher.home

import java.util.UUID
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class GitCheckpointTest {
    @get:Rule val tmp = TemporaryFolder()

    @Test fun preservesSeparateIndexAndWorkingTreesAcrossReopen() {
        val dir = tmp.newFolder().toPath()
        val head = "a".repeat(40)
        val index = "b".repeat(40)
        val work = "c".repeat(40)
        val point = GitCheckpoint(UUID.randomUUID().toString(), 10, "改前", "main", "$head:$index:$work")
        point.save(dir)
        point.copy(id = UUID.randomUUID().toString(), time = 20, snapshot = ":$index:$work").save(dir)
        val (unborn, saved) = GitCheckpoint.list(dir)
        assertEquals(index, unborn.plan("main", ":$index:$work") { error("unexpected HEAD lookup") }.index)
        val same = saved.plan("main", "$head:$index:$work") { error("unexpected HEAD lookup") }
        assertFalse(same.changed)
        assertFalse(same.crossed)
        assertEquals(index, saved.index)
        assertEquals(work, saved.work)
        val headTree = "d".repeat(40)
        for ((branch, commit) in listOf("main" to work, "other" to head, "main" to "")) {
            val plan = saved.plan(branch, "$commit:$index:$work") { headTree }
            assertTrue(plan.crossed)
            assertTrue(plan.changed)
            assertEquals(headTree, plan.index)
            assertEquals(work, plan.work)
            assertFalse(plan.matches("renamed", plan.snapshot))
            assertFalse(plan.matches(branch, "$commit:$headTree:$work"))
            assertFalse(plan.matches(branch, "$commit:$index:$index"))
            assertFalse(plan.matches(branch, "$headTree:$index:$work"))
        }
        val afterFirstCommit = unborn.plan("main", "$head:$headTree:$work") { headTree }
        assertTrue(afterFirstCommit.crossed)
        assertFalse(afterFirstCommit.changed)
    }
}
