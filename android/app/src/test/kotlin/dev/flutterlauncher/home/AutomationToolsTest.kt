package dev.flutterlauncher.home

import org.junit.Assert.assertThrows
import org.junit.Test

class AutomationToolsTest {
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
