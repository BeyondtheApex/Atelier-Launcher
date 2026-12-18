package dev.flutterlauncher.home

import java.io.IOException
import org.junit.Assert.*
import org.junit.Test

class GitEndpointTest {
    @Test fun remoteOperationsRequireReviewedStateAndRejectOverrideArguments() {
        for (name in listOf("git.fetch", "git.pull", "git.resolve", "git.push")) {
            val schema = GitAgentTools.describe(name)
            val args = mutableMapOf<String, Any>("snapshot" to "reviewed", "target" to "selected")
            if (name == "git.resolve") args["resolutions"] = listOf(mapOf("path" to "a", "mode" to "ours"))
            OperationSchema.arguments(schema, args)
            for (invalid in listOf(args - "target", args - "snapshot", args + ("force" to true),
                args + ("url" to "https://example.com/other.git"))) {
                assertThrows(HostError::class.java) { OperationSchema.arguments(schema, invalid) }
            }
        }
    }

    @Test fun readGrantsCannotChangeTheIndexOrSynchronize() {
        for (name in GitAgentTools.names) {
            assertFalse(GitAgentTools.allowed(name, ""))
            assertTrue(GitAgentTools.allowed(name, "edit"))
            assertEquals(name in setOf("git.status", "git.diff", "git.conflict"), GitAgentTools.allowed(name, "read"))
        }
    }

    @Test fun largeConflictCanBeReadWithoutSplittingUnicode() {
        val text = "文".repeat(29999) + "🌙尾"
        val start = GitAgentTools.chunk(text, 0)
        val end = GitAgentTools.chunk(text, (start.getValue("nextOffset") as Int).toLong())
        assertEquals("🌙尾", end["content"])
        assertEquals(text, start["content"].toString() + end["content"])
        assertFalse(end.containsKey("nextOffset"))
    }

    @Test fun branchesRejoinAtSharedAncestor() {
        fun commit(id: String, parents: String) = listOf(id, "", "", "", parents, "")
        val rows = graphRows(listOf(commit("merge", "local remote"), commit("local", "base"),
            commit("remote", "base"), commit("base", "")))
        assertEquals(listOf("local", "remote"), rows.first().below)
        assertEquals(listOf("base", "remote"), rows[2].above)
        assertEquals(1, rows[2].node)
        assertEquals(listOf("base"), rows.last().above)
        assertTrue(rows.last().below.isEmpty())
    }

    @Test fun foldingDirectoryKeepsSiblingsVisible() {
        val files = listOf("Mlib/a", "Alib/sub/b", "Dlib-b/file").map { GitChange(it, "") }
        assertEquals(listOf("lib", "lib-b", "lib-b/file"), fileRows(files, true, setOf("lib")).map { it.path })
        assertEquals(3, fileRows(files, false, setOf("lib")).count { it.change != null && it.depth == 0 })
    }

    @Test fun clearingDescriptionDoesNotClearWebsiteOrChangeVisibility() {
        val previous = RepositoryDetails("桌面", "https://example.org")
        assertEquals(mapOf("description" to ""), previous.copy(description = "").changes(previous))
        assertTrue(previous.changes(previous).isEmpty())
        assertEquals(mapOf("homepage" to ""), previous.copy(homepage = "").changes(previous))
    }

    @Test fun optionalWebsiteRejectsCredentialsAndNonWebSchemes() {
        assertTrue(RepositoryDetails().validHomepage)
        assertTrue(RepositoryDetails(homepage = "https://example.org/desktop").validHomepage)
        for (bad in listOf("file:///tmp/page", "https://name:password@example.org", "example.org"))
            assertFalse(RepositoryDetails(homepage = bad).validHomepage)
    }

    @Test fun limitsSavedGitHubCredentialsToTheExpectedHostAndRepository() {
        assertEquals("org/name", GitEndpoint.parse("https://github.com/org/name.git").githubPath)
        assertEquals("org/name", GitEndpoint.parse("git@github.com:org/name.git").githubPath)
        for (url in listOf("https://github.com.other.org/org/name", "https://github.com:444/org/name",
            "https://github.com/org/%2Fname", "https://github.com/org/../name")) {
            assertNull(GitEndpoint.parse(url).githubPath)
        }
    }

    @Test fun rejectsUnsafeRemoteNames() {
        assertTrue(ProjectGit.validRemote("backup_2"))
        for (name in listOf("../other", "/repo", "with spaces", "-force", ""))
            assertFalse(ProjectGit.validRemote(name))
    }

    @Test fun acceptsCommonRemoteFormsAndScopesTrustByPort() {
        val ssh = GitEndpoint.parse("git@example.org:group/project.git")
        assertEquals("ssh://git@example.org/group/project.git", ssh.url)
        assertEquals(ssh, GitEndpoint.parse("ssh://example.org/group/project.git"))
        assertNotEquals(ssh.host, GitEndpoint.parse("ssh://git@example.org:2222/group/project.git").host)
        assertFalse(GitEndpoint.parse("https://example.org/org/p").ssh)
    }

    @Test fun rejectsLocalTransportsAndCredentialsInRemoteConfig() {
        for (url in listOf("file:///tmp/project", "git://example.org/p", "http://example.org/p",
            "https://user:token@example.org/p", "https://example.org/p?token=secret",
            "ssh://user:password@example.org/p", "git@example.org:repo\nextra")) {
            assertThrows(IOException::class.java) { GitEndpoint.parse(url) }
        }
    }
}
