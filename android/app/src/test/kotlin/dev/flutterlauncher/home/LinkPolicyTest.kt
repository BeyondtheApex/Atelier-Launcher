package dev.flutterlauncher.home

import org.junit.Assert.*
import org.junit.Test

class LinkPolicyTest {
    @Test fun remoteOperationsAreProjectScoped() {
        assertTrue(ProjectTools.NAMES.containsAll(LinkPolicy.operations))
        assertTrue(LinkPolicy.operations.containsAll(listOf("files.read", "files.applyPatch", "build.start", "preview.reload")))
        assertFalse(LinkPolicy.operations.any { it.startsWith("runtime.") || it.startsWith("profiles.") ||
            it.startsWith("backups.") || it == "packages.usage" })
    }

    @Test fun onlyPreviewLifecycleBypassesLocalRuntimeReview() {
        assertEquals(setOf("preview.start", "preview.restart", "preview.stop"), LinkPolicy.previews)
        assertTrue(LinkPolicy.operations.containsAll(LinkPolicy.previews))
        val receipt = RuntimeActions.Action("a", "link:abc", "preview.start", "jit",
            null, null, null, "submitted", null).receipt()
        assertEquals("abc", receipt["requestId"])
        assertEquals("submitted", receipt["state"])
    }
}
