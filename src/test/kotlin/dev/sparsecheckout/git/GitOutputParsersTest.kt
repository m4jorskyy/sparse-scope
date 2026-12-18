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

    @Test
    fun `parseConfigGetRegexp handles spaces in values and preserves last override`() {
        val parsed = GitOutputParsers.parseConfigGetRegexp(
            listOf(
                "core.sparseCheckout true",
                "core.sparseCheckoutCone true",
                "remote.origin.url https://example.com/my repo.git",
                "remote.origin.promisor true",
                "core.sparsecheckoutcone false",
                "core.sparsecheckoutcone true",
            )
        )
        assertEquals("true", parsed["core.sparsecheckout"])
        assertEquals("true", parsed["core.sparsecheckoutcone"])
        assertEquals("https://example.com/my repo.git", parsed["remote.origin.url"])
        assertEquals("true", parsed["remote.origin.promisor"])
    }

    @Test
    fun `chunkPathsByByteBudget packs large lists into minimal safe chunks`() {
        val paths = (0 until 500).map { "services/domain/service_%03d".format(it) }
        // 128 KB easily holds all 500 paths in a single invocation
        val singleChunk = GitOutputParsers.chunkPathsByByteBudget(paths, 128_000)
        assertEquals(1, singleChunk.size)
        assertEquals(paths, singleChunk.first())

        // Tight budget splits deterministically without losing any element
        val multiChunks = GitOutputParsers.chunkPathsByByteBudget(paths, 2_048)
        assertTrue(multiChunks.size > 1)
        assertEquals(paths, multiChunks.flatten())
    }

    @Test
    fun `parseConeSparseCheckoutFile extracts active cone roots and detects non-cone patterns`() {
        // Root-only cone
        assertEquals(emptySet<String>(), GitOutputParsers.parseConeSparseCheckoutFile(listOf("/*", "!/*/")))

        // Nested paths with parent exclusions, spaces, and # prefix
        val coneLines = listOf(
            "/*",
            "!/*/",
            "/services/",
            "!/services/*/",
            "/services/auth/",
            "/services/new-local/",
            "/my folder/",
            "/#hashdir/",
        )
        assertEquals(
            setOf("services/auth", "services/new-local", "my folder", "#hashdir"),
            GitOutputParsers.parseConeSparseCheckoutFile(coneLines),
        )

        // Non-cone wildcard or file patterns return null
        assertNull(GitOutputParsers.parseConeSparseCheckoutFile(listOf("/*", "!/*/", "*.md")))
        assertNull(GitOutputParsers.parseConeSparseCheckoutFile(listOf("/services/auth/App.kt")))
        assertNull(GitOutputParsers.parseConeSparseCheckoutFile(listOf("/services/")))
    }

    @Test
    fun `parseGitConfigCoreSparse parses core flags and ignores other sections or comments`() {
        val cfg = """
            [core]
                bare = false
                sparseCheckout = true # enabled
                sparseCheckoutCone = false ; comment
                sparseCheckoutCone = true
            [core "subsection"]
                sparseCheckout = false
            [remote "origin"]
                url = https://example.com/repo.git
        """.trimIndent()

        val parsed = GitOutputParsers.parseGitConfigCoreSparse(cfg)
        assertEquals(true, parsed.sparseCheckout)
        assertEquals(true, parsed.sparseCheckoutCone)

        val disabled = GitOutputParsers.parseGitConfigCoreSparse("[core]\n\tsparseCheckout = false\n")
        assertEquals(false, disabled.sparseCheckout)
        assertNull(disabled.sparseCheckoutCone)
    }

    @Test
    fun `extractWarningLines keeps genuine git warnings and ignores normal paths`() {
        val stderr = """
            Updating files: 100% (42/42), done.
            create mode 100644 docs/warning:example/readme.md
            warning: The following paths are not up to date and were left despite sparse patterns:
            remote: warning: something minor
            warning: The following paths are not up to date and were left despite sparse patterns:
        """.trimIndent()

        assertEquals(
            listOf(
                "warning: The following paths are not up to date and were left despite sparse patterns:",
                "remote: warning: something minor",
            ),
            GitOutputParsers.extractWarningLines(stderr),
        )
    }
}
