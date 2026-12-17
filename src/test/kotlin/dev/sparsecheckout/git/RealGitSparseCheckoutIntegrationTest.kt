package dev.sparsecheckout.git

import dev.sparsecheckout.model.ConeSelectionEngine
import dev.sparsecheckout.model.ConeSelectionState
import dev.sparsecheckout.model.DirectoryTree
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path

/**
 * End-to-end verification of the Git sparse-checkout (--cone) CLI protocol against a real local
 * Git repository, verifying ls-tree, sparse-checkout set/add, sibling expansion, and dirty status checks.
 */
class RealGitSparseCheckoutIntegrationTest {

    @Test
    fun `full sparse clone, add, sibling-expansion removal, and dirty check work with real git`(
        @TempDir tempDir: Path,
    ) {
        val origin = tempDir.resolve("origin")
        Files.createDirectories(origin)

        git(origin, "init")
        git(origin, "config", "user.email", "test@example.com")
        git(origin, "config", "user.name", "Test User")

        writeFile(origin.resolve("README.md"), "# Monorepo")
        writeFile(origin.resolve("services/auth/Auth.kt"), "class Auth")
        writeFile(origin.resolve("services/billing/Billing.kt"), "class Billing")
        writeFile(origin.resolve("services/orders/Orders.kt"), "class Orders")
        writeFile(origin.resolve("libs/shared utils/Util.kt"), "class Util")

        git(origin, "add", ".")
        git(origin, "commit", "-m", "initial monorepo commit")

        // Step 1: metadata clone
        val cloneDir = tempDir.resolve("workspace")
        git(tempDir, "clone", "--no-checkout", "--sparse", "--", origin.toString(), cloneDir.fileName.toString())

        // Inspect directory tree from HEAD without checking out working tree yet
        val treeSha = git(cloneDir, "rev-parse", "--verify", "-q", "HEAD^{tree}").trim()
        assertTrue(treeSha.isNotEmpty())

        val lsTreeBytes = gitBytes(cloneDir, "ls-tree", "-r", "-d", "-z", "--name-only", treeSha)
        val tree = DirectoryTree.fromPaths(GitOutputParsers.parseLsTreeNullSeparated(lsTreeBytes))
        assertTrue(tree.contains("services/auth"))
        assertTrue(tree.contains("services/billing"))
        assertTrue(tree.contains("services/orders"))
        assertTrue(tree.contains("libs/shared utils"))

        // Step 2: finalize cone checkout with `services` selected (direct CLI args, no --stdin)
        git(cloneDir, "sparse-checkout", "init", "--cone")
        git(cloneDir, "sparse-checkout", "set", "--cone", "--", "services")
        git(cloneDir, "checkout")

        assertTrue(Files.exists(cloneDir.resolve("README.md")))
        assertTrue(Files.exists(cloneDir.resolve("services/auth/Auth.kt")))
        assertTrue(Files.exists(cloneDir.resolve("services/orders/Orders.kt")))
        assertFalse(Files.exists(cloneDir.resolve("libs/shared utils/Util.kt")))

        // Quick 1-click add of directory with spaces via direct CLI argument
        git(cloneDir, "sparse-checkout", "add", "--", "libs/shared utils")
        assertTrue(Files.exists(cloneDir.resolve("libs/shared utils/Util.kt")))

        val activeList = GitOutputParsers.parseSparseCheckoutList(
            git(cloneDir, "sparse-checkout", "list").lines()
        )
        assertEquals(setOf("services", "libs/shared utils"), activeList)

        // Dirty file check before sibling-expansion removal of services/orders
        writeFile(cloneDir.resolve("services/orders/Orders.kt"), "class OrdersModified")
        writeFile(cloneDir.resolve("services/orders/local.tmp"), "untracked")

        val baseline = ConeSelectionState.fromRoots(activeList)
        val afterUncheck = ConeSelectionEngine.deselect("services/orders", baseline, tree)
        val diff = ConeSelectionEngine.computeDiff(baseline, afterUncheck, tree)

        assertEquals(setOf("services/orders"), diff.removedPaths)
        assertTrue(diff.addedPaths.isEmpty())

        val statusBytes = gitBytes(
            cloneDir,
            "status", "--porcelain=v1", "-z", "-uall", "--", *diff.removedPaths.toTypedArray(),
        )
        val dirtyCheck = GitOutputParsers.parsePorcelainStatusNullSeparated(statusBytes)
        assertEquals(listOf("services/orders/Orders.kt"), dirtyCheck.trackedDirtyFiles.map { it.path })
        assertEquals(listOf("services/orders/local.tmp"), dirtyCheck.untrackedFiles.map { it.path })

        // Clean tracked change and apply sibling-expanded set
        git(cloneDir, "checkout", "--", "services/orders/Orders.kt")
        Files.delete(cloneDir.resolve("services/orders/local.tmp"))

        val targetDirs = diff.targetConePaths.sorted().toTypedArray()
        git(cloneDir, "sparse-checkout", "set", "--cone", "--", *targetDirs)

        assertTrue(Files.exists(cloneDir.resolve("services/auth/Auth.kt")))
        assertTrue(Files.exists(cloneDir.resolve("services/billing/Billing.kt")))
        assertTrue(Files.exists(cloneDir.resolve("libs/shared utils/Util.kt")))
        assertFalse(Files.exists(cloneDir.resolve("services/orders/Orders.kt")))

        // Promote partial parent `services` (which currently has auth + billing) back to full `services`
        // using diff.addedConeRoots (single root arg, not exploded siblings) and verify existing files stay intact.
        writeFile(cloneDir.resolve("services/auth/local-keep.txt"), "keep-me")
        val partialBaseline = ConeSelectionState.fromRoots(
            GitOutputParsers.parseSparseCheckoutList(git(cloneDir, "sparse-checkout", "list").lines())
        )
        val promotedTarget = ConeSelectionEngine.select("services", partialBaseline)
        val promoteDiff = ConeSelectionEngine.computeDiff(partialBaseline, promotedTarget, tree)

        assertTrue(promoteDiff.isPurelyAdditive)
        assertEquals(setOf("services"), promoteDiff.addedConeRoots)
        git(cloneDir, "sparse-checkout", "add", "--", *promoteDiff.addedConeRoots.toTypedArray())

        assertTrue(Files.exists(cloneDir.resolve("services/orders/Orders.kt")))
        assertTrue(Files.exists(cloneDir.resolve("services/auth/local-keep.txt")))
        val finalActive = GitOutputParsers.parseSparseCheckoutList(git(cloneDir, "sparse-checkout", "list").lines())
        assertEquals(setOf("services", "libs/shared utils"), finalActive)
    }

    private fun writeFile(path: Path, content: String) {
        Files.createDirectories(path.parent)
        Files.writeString(path, content, StandardCharsets.UTF_8)
    }

    private fun git(cwd: Path, vararg args: String, stdin: String? = null): String {
        return String(gitBytes(cwd, *args, stdin = stdin), StandardCharsets.UTF_8)
    }

    private fun gitBytes(cwd: Path, vararg args: String, stdin: String? = null): ByteArray {
        val process = ProcessBuilder(listOf("git") + args)
            .directory(cwd.toFile())
            .start()
        if (stdin != null) {
            process.outputStream.use { out ->
                out.write(stdin.toByteArray(StandardCharsets.UTF_8))
                out.flush()
            }
        } else {
            process.outputStream.close()
        }
        val stdout = process.inputStream.readAllBytes()
        val stderr = process.errorStream.readAllBytes()
        val exitCode = process.waitFor()
        assertEquals(
            0,
            exitCode,
            "git ${args.joinToString(" ")} failed (rc=$exitCode): ${String(stderr, StandardCharsets.UTF_8)}",
        )
        return stdout
    }
}
