package dev.flutterlauncher.home

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MotionGateTest {
    @Test fun mixedFeedFiltersTheSameValuesAsTheHub() {
        val handle = MotionGate(.04f)
        val hub = MotionGate(.04f)
        assertFalse(handle.accept(0, listOf(0.0, 0.0)))
        for ((i, x) in listOf(0.0, .01, .02, .03, .05).withIndex()) {
            val ns = i * 350_000_000L
            val send = handle.accept(ns, listOf(x, 0.0, 9.8))
            assertEquals(hub.accept(ns, x.toFloat(), 0f, 9.8f), send)
            assertEquals(i !in 2..3, send)
        }
    }

    @Test fun settlesWithoutDriftAndWakesOnFirstTilt() {
        val gate = MotionGate(.015f)
        assertTrue(gate.accept(0, .07f, .05f, 9.8f))
        assertTrue(gate.accept(640_000_000, .08f, .05f, 9.8f))
        assertFalse(gate.accept(660_000_000, .07f, .05f, 9.8f))
        assertTrue(gate.idle)
        assertEquals(66_667, gate.periodUs(33_333))
        assertEquals(100_000, gate.periodUs(100_000))
        assertTrue(gate.accept(730_000_000, .12f, .05f, 9.8f))
        assertFalse(gate.idle)
        assertEquals(33_333, gate.periodUs(33_333))
    }

    @Test fun slowMotionAccumulatesAndResumeHasAFreshBaseline() {
        val gate = MotionGate(.015f)
        assertTrue(gate.accept(0, 0f, 0f, 9.8f))
        for (i in 1..3) assertFalse(gate.accept(i * 1_000_000_000L, .004f * i, 0f, 9.8f))
        assertTrue(gate.accept(4_000_000_000L, .016f, 0f, 9.8f))
        assertFalse(gate.accept(5_000_000_000L, .016f, 0f, 9.8f))
        gate.reset()
        assertFalse(gate.idle)
        assertFalse(gate.accept(6_000_000_000L, Float.NaN, 0f, 9.8f))
        assertTrue(gate.accept(7_000_000_000L, .016f, 0f, 9.8f))
    }

    @Test fun independentReadersAndMonotonicTimeReset() {
        val first = MotionGate(.015f)
        val second = MotionGate(.015f)
        first.accept(0, 0f, 0f, 9.8f)
        assertFalse(first.accept(750_000_000, 0f, 0f, 9.8f))
        assertTrue(second.accept(750_000_000, 0f, 0f, 9.8f))
        assertTrue(first.idle)
        assertTrue(first.accept(1, 0f, 0f, 9.8f))
    }
}
