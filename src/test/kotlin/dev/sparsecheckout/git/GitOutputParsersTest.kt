package dev.sparsecheckout.git

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import java.nio.charset.StandardCharsets

class GitOutputParsersTest {

    @Test
    fun `parseLsTreeNullSeparated handles spaces and unicode names`() {
        val raw = "services/auth\u0000services/my dir\u0000usługi/płatności\u0000\u0000"
            .toByteArray(StandardCharsets.UTF_8)
        val parsed = GitOutputParsers.parseLsTreeNullSeparated(raw)

        assertEquals(
            listOf("services/auth", "services/my dir", "usługi/płatności"),
            parsed,
        )
    }

    @Test
    fun `parseSparseCheckoutList normalizes paths and ignores root markers`() {
        val parsed = GitOutputParsers.parseSparseCheckoutList(
            listOf("/*", "!/*/", "", "/services/billing/", "libs/core")
        )
        assertEquals(setOf("services/billing", "libs/core"), parsed)
    }

    @Test
    fun `parsePorcelainStatusNullSeparated separates tracked, untracked, and renames`() {
        val raw = (
            " M services/billing/App.kt\u0000" +
                "R  services/billing/New.kt\u0000services/billing/Old.kt\u0000" +
                "?? services/billing/local.env\u0000" +
                "!! services/billing/build/out.jar\u0000"
            ).toByteArray(StandardCharsets.UTF_8)

        val check = GitOutputParsers.parsePorcelainStatusNullSeparated(raw)

        assertTrue(check.hasTrackedChanges)
        assertTrue(check.hasUntrackedFiles)
        assertEquals(
            listOf("services/billing/App.kt", "services/billing/New.kt"),
            check.trackedDirtyFiles.map { it.path },
        )
        assertEquals(
            listOf("services/billing/local.env"),
            check.untrackedFiles.map { it.path },
        )
    }

    @Test
    fun `isPartialCloneUnsupportedError detects server errors`() {
        assertTrue(GitOutputParsers.isPartialCloneUnsupportedError("fatal: filtering not recognized by server"))
        assertTrue(GitOutputParsers.isPartialCloneUnsupportedError("warning: remote does not support --filter"))
        assertFalse(GitOutputParsers.isPartialCloneUnsupportedError("fatal: repository not found"))
    }

    @Test
    fun `parseRemoteBranches extracts branch names from ls-remote`() {
        val branches = GitOutputParsers.parseRemoteBranches(
            listOf(
                "abc123\trefs/heads/main",
                "def456\trefs/heads/feature/sparse",
                "789000\trefs/tags/v1.0.0",
            )
        )
        assertEquals(listOf("feature/sparse", "main"), branches)
    }

    @Test
    fun `deriveDirectoryNameFromUrl handles https, ssh, and local paths`() {
        assertEquals("monorepo", GitOutputParsers.deriveDirectoryNameFromUrl("https://github.com/org/monorepo.git"))
        assertEquals("monorepo", GitOutputParsers.deriveDirectoryNameFromUrl("git@github.com:org/monorepo.git"))
        assertEquals("repo", GitOutputParsers.deriveDirectoryNameFromUrl("/tmp/repos/repo/"))
    }
}
