package dev.flutterlauncher.home

import org.junit.Assert.*
import org.junit.Test

class SourceToolsTest {
    @Test fun sourceSelectionDoesNotDelegateMountsOrAdministration() {
        for (builtin in listOf(false, true)) {
            for (op in listOf("sources.grant", "sources.patch", "packages.removeShared", "packages.link")) {
                assertFalse(SourceTools.allowed(op, "edit", builtin))
                assertFalse(op in SourceTools.names || op in LinkPolicy.operations)
            }
            assertTrue(SourceTools.allowed("packages.shared", "read", builtin))
            assertFalse(SourceTools.allowed("packages.createShared", "read", builtin))
            assertFalse(SourceTools.allowed("packages.addShared", "read", builtin))
            assertTrue(SourceTools.allowed("packages.createShared", "edit", builtin))
            assertEquals(!builtin, SourceTools.allowed("packages.addShared", "edit", builtin))
        }
    }

    @Test fun scriptNeedsSeparateConsentAndControl() {
        val tools = listOf("ui.script", "ui.control", "dart.start", "dart.read", "dart.cancel")
        fun allowed(selected: List<String>) = AutomationTools.runtimeAllowed("builtin", "edit", true, true, true, true, selected, "ui.script")
        assertTrue(allowed(tools))
        for (tool in tools) assertFalse(allowed(tools - tool))
    }
}
