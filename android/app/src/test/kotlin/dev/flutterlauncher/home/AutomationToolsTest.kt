package dev.flutterlauncher.home

import org.junit.Assert.assertThrows
import org.junit.Assert.assertEquals
import org.json.JSONObject
import org.junit.Test

class AutomationToolsTest {
    @Test fun dragInterpolatesReversalAndReleasesOnTheFinalFrame() {
        val args = JSONObject("""{"events":[{"frame":3,"drag":[[0,0.5,0.8],[4,0.5,0.2],[6,0.5,0.6]]}]}""")
        val actions = RenderMedia.timeline(args, 10, false)
        assertEquals((3..9).toList(), actions.keys.toList())
        assertEquals("down", actions.getValue(3).single().getString("phase"))
        assertEquals(0.5, actions.getValue(5).single().getDouble("y"), 1e-8)
        assertEquals(0.4, actions.getValue(8).single().getDouble("y"), 1e-8)
        assertEquals("up", actions.getValue(9).single().getString("phase"))
        assertThrows(IllegalArgumentException::class.java) { RenderMedia.timeline(args, 9, false) }
        assertThrows(IllegalArgumentException::class.java) { RenderMedia.timeline(args.put("clock", "realtime"), 10, false) }
    }

    @Test fun overlappingDragsAndRawPointerActionsAreRejected() {
        val drag = JSONObject("""{"frame":1,"drag":[[0,0.2,0.3],[4,0.6,0.4]]}""")
        val args = JSONObject().put("events", org.json.JSONArray().put(drag).put(drag))
        assertThrows(IllegalArgumentException::class.java) { RenderMedia.timeline(args, 8, false) }
        assertThrows(HostError::class.java) { AutomationTools.validateControl(mapOf("action" to "_touch", "id" to 1)) }
    }

    @Test fun scriptsCannotRetargetOrDispatchOtherHostOperations() {
        for (payload in listOf(
            mapOf("action" to "inspect", "session" to "another"),
            mapOf("action" to "tap", "targetProject" to "another", "id" to 1),
            mapOf("action" to "files.applyPatch"),
            mapOf("action" to "tap"),
            mapOf("action" to "setText", "label" to "Query", "text" to 7),
            mapOf("action" to "scrollTo", "tree" to "elements", "id" to 3)
        )) assertThrows(HostError::class.java) { AutomationTools.validateControl(payload) }
    }

    @Test fun controlsAcceptStableSelectorsAndWaits() {
        AutomationTools.validateControl(mapOf("action" to "inspect", "tree" to "elements", "key" to "result"))
        AutomationTools.validateControl(mapOf("action" to "wait", "absent" to true, "label" to "Loading", "timeoutMs" to 5000))
        AutomationTools.validateControl(mapOf("action" to "tap", "role" to "button", "within" to 10, "label" to "Save"))
        AutomationTools.validateControl(mapOf("action" to "scrollTo", "tree" to "elements", "id" to 4, "offset" to 600))
    }

    @Test fun launchingAnAutomationScriptRequiresAnExplicitSession() {
        assertThrows(HostError::class.java) {
            OperationSchema.arguments(AutomationTools.describe(AutomationTools.SCRIPT), mapOf("source" to "print(1);"))
        }
    }
}
