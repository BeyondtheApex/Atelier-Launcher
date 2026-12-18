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

    @Test fun linkGitUsesOnlyReviewedOperationsAndPhoneConfiguredRemotes() {
        assertEquals(GitAgentTools.names + "git.init", LinkPolicy.git)
        assertFalse("git.init" in GitAgentTools.names)
        for (name in LinkPolicy.git) {
            val contract = GitAgentTools.describeLink(name)
            val schema = contract.getValue("parameters") as Map<*, *>
            assertEquals(false, schema["additionalProperties"])
            val required = schema["required"] as? List<*> ?: emptyList<String>()
            if (name !in GitAgentTools.read && name != "git.init") assertTrue("snapshot" in required)
            if (name in listOf("git.fetch", "git.pull", "git.push", "git.resolve")) assertTrue("target" in required)
            val fields = (schema["properties"] as Map<*, *>).keys
            assertTrue(fields.none { it in listOf("url", "remote", "key", "token", "project", "force") })
        }
        assertThrows(IllegalArgumentException::class.java) { GitAgentTools.describeLink("git.remote") }
        assertThrows(HostError::class.java) {
            OperationSchema.arguments(GitAgentTools.describeLink("git.init"), mapOf("url" to "https://example.org"))
        }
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
