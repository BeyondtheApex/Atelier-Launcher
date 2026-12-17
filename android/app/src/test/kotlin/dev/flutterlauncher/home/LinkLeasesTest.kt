package dev.flutterlauncher.home

import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.TimeUnit

class LinkLeasesTest {
    private class Transfer(override var finished: Boolean = false) : LinkLeases.Tunnel {
        var closed = false
        override fun close() { closed = true }
    }

    @Test fun reconnectAfterTrayCrashDoesNotExhaustSlots() {
        val pool = LinkLeases()
        val active = Transfer()
        val live = pool.prepare("live", "a")
        pool[live].tunnel = active
        repeat(12) {
            val lease = pool.prepare("request-$it", "a")
            assertEquals(lease, pool.prepare("request-$it", "a"))
            pool[lease].tunnel = Transfer(finished = true)
        }
        assertTrue(pool.valid(live, "a"))
        assertFalse(active.closed)
        pool.close()
        assertTrue(active.closed)
    }

    @Test fun reservationsExpireButActiveTransfersAreNeverEvicted() {
        var time = 0L
        val pool = LinkLeases { time }
        repeat(3) { pool[pool.prepare("active-$it", "a")].tunnel = Transfer() }
        val abandoned = pool.prepare("abandoned", "a")
        assertEquals("busy", assertThrows(HostError::class.java) { pool.prepare("next", "a") }.code)
        time = TimeUnit.SECONDS.toNanos(31)
        val next = pool.prepare("next", "a")
        assertFalse(pool.valid(abandoned, "a"))
        pool[next].tunnel = Transfer()
        time *= 2
        assertEquals("busy", assertThrows(HostError::class.java) { pool.prepare("extra", "a") }.code)
        pool.release(next)
        pool.release(next)
        assertTrue(pool.valid(pool.prepare("extra", "a"), "a"))
    }

    @Test fun replacementInvalidatesAllOldHandlesEvenOnPrepareRetry() {
        val pool = LinkLeases()
        val old = pool.prepare("retry", "a")
        val other = pool.prepare("other", "a")
        val transfer = Transfer()
        pool[old].tunnel = transfer
        assertFalse(pool.valid(old, "b"))
        assertTrue(transfer.closed)
        val fresh = pool.prepare("retry", "b")
        assertNotEquals(old, fresh)
        assertEquals("workspace_expired", assertThrows(HostError::class.java) { pool[other] }.code)
        assertTrue(pool.valid(fresh, "b"))
        assertFalse(pool.valid(fresh, null))
    }
}
