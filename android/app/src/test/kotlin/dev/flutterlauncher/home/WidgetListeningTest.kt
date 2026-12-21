package dev.flutterlauncher.home

import org.junit.Assert.assertEquals
import org.junit.Test

class WidgetListeningTest {
    @Test fun onlyFirstAndLastVisibleWidgetsSwitchDelivery() {
        val events = mutableListOf<Boolean>()
        val gate = WidgetListening { events.add(it) }
        gate.setForeground(true)
        gate.setActive(7, true)
        gate.setActive(7, true)
        gate.setActive(9, true)
        gate.setActive(7, false)
        assertEquals(listOf(true), events)
        gate.setActive(9, false)
        gate.setActive(9, false)
        gate.setForeground(false)
        gate.setForeground(true)
        assertEquals(listOf(true, false), events)
    }

    @Test fun backgroundChangesAreAppliedOnlyOnResume() {
        val events = mutableListOf<Boolean>()
        val gate = WidgetListening { events.add(it) }
        gate.setActive(21, true)
        gate.setActive(21, false)
        gate.setForeground(true)
        assertEquals(emptyList<Boolean>(), events)
        gate.setActive(22, true)
        gate.setForeground(false)
        gate.setActive(23, true)
        gate.setActive(22, false)
        gate.setForeground(true)
        gate.setActive(23, false)
        assertEquals(listOf(true, false, true, false), events)
    }
}
