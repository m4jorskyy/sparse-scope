package dev.sparsecheckout.search

import dev.sparsecheckout.model.CheckState
import dev.sparsecheckout.model.ConeSelectionState
import dev.sparsecheckout.model.DirectoryTree
import dev.sparsecheckout.model.StatusFilter
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

class DirectorySearchAndCompactTreeTest {

    @Test
    fun `matcher supports path fragments, multi-token AND, and folder subsequence`() {
        val path = "backend/services/order-service/api"

        val frag = DirectorySearchMatcher.match(path, "services/order")
        assertNotNull(frag)
        assertTrue(frag!!.matchedIndices.isNotEmpty())

        val multi = DirectorySearchMatcher.match(path, "backend api")
        assertNotNull(multi)

        val subseq = DirectorySearchMatcher.match("services/order-service", "ordsvc")
        assertNotNull(subseq)
        assertEquals(6, subseq!!.matchedIndices.size)

        assertNull(DirectorySearchMatcher.match(path, "billing"))
        assertNull(DirectorySearchMatcher.match(path, "backend missing"))
    }

    @Test
    fun `compact tree builder collapses single-child chains with matching state`() {
        val tree = DirectoryTree.fromPaths(
            listOf(
                "backend/services/payments/billing/api",
                "backend/services/payments/billing/worker",
            )
        )
        val result = CompactTreeBuilder.build(
            tree = tree,
            activeSelection = ConeSelectionState.EMPTY,
            pendingSelection = ConeSelectionState.EMPTY,
            compactMiddlePaths = true,
        )

        assertEquals(1, result.roots.size)
        val root = result.roots.first()
        assertEquals("backend/services/payments/billing", root.fullPath)
        assertEquals("backend/services/payments/billing", root.displayLabel)
        assertEquals(listOf("api", "worker"), root.children.map { it.displayLabel })
    }

    @Test
    fun `compact tree builder does not swallow explicit cone root boundary`() {
        val tree = DirectoryTree.fromPaths(listOf("a/b/c"))
        val active = ConeSelectionState.fromRoots(setOf("a/b"))

        val result = CompactTreeBuilder.build(
            tree = tree,
            activeSelection = active,
            pendingSelection = active,
            compactMiddlePaths = true,
        )

        assertEquals(1, result.roots.size)
        val aNode = result.roots.first()
        assertEquals("a", aNode.fullPath)
        assertEquals(CheckState.INDETERMINATE, aNode.activeCheckState)

        assertEquals(1, aNode.children.size)
        val bNode = aNode.children.first()
        assertEquals("a/b", bNode.fullPath)
        assertEquals("b", bNode.displayLabel)
        assertEquals(CheckState.CHECKED, bNode.activeCheckState)
        assertEquals(listOf("a/b/c"), bNode.children.map { it.fullPath })
    }

    @Test
    fun `search filters tree, compacts non-matched ancestors, and calculates highlight ranges`() {
        val tree = DirectoryTree.fromPaths(
            listOf(
                "services/payments/billing/api",
                "services/payments/invoices/api",
                "services/auth/core",
                "frontend/web/dashboard",
            )
        )
        val result = CompactTreeBuilder.build(
            tree = tree,
            activeSelection = ConeSelectionState.fromRoots(setOf("services/auth")),
            pendingSelection = ConeSelectionState.fromRoots(setOf("services/auth")),
            statusFilter = StatusFilter.ALL,
            searchQuery = "billing",
            compactMiddlePaths = true,
        )

        assertTrue(result.isFiltered)
        assertEquals(2, result.totalDirectMatches) // billing and billing/api
        assertEquals(1, result.roots.size)
        val compacted = result.roots.first()
        assertEquals("services/payments/billing", compacted.fullPath)
        assertEquals("services/payments/billing", compacted.displayLabel)
        assertTrue(compacted.isDirectMatch)
        assertTrue(compacted.highlightRangesInLabel.isNotEmpty())
        val highlightedText = compacted.highlightRangesInLabel.joinToString("") {
            compacted.displayLabel.substring(it)
        }
        assertEquals("billing", highlightedText)
    }

    @Test
    fun `status filter separates checked-out and excluded folders`() {
        val tree = DirectoryTree.fromPaths(listOf("services/auth", "services/billing", "libs/core"))
        val active = ConeSelectionState.fromRoots(setOf("services/auth"))

        val checkedOnly = CompactTreeBuilder.build(
            tree = tree,
            activeSelection = active,
            pendingSelection = active,
            statusFilter = StatusFilter.CHECKED_OUT,
        )
        assertEquals(listOf("services"), checkedOnly.roots.map { it.fullPath })
        assertEquals(listOf("services/auth"), checkedOnly.roots.first().children.map { it.fullPath })

        val excludedOnly = CompactTreeBuilder.build(
            tree = tree,
            activeSelection = active,
            pendingSelection = active,
            statusFilter = StatusFilter.EXCLUDED,
            compactMiddlePaths = false,
        )
        val excludedPaths = collectPaths(excludedOnly.roots)
        assertFalse("services/auth" in excludedPaths)
        assertTrue("services/billing" in excludedPaths)
        assertTrue("libs/core" in excludedPaths)
    }

    @Test
    fun `handles 50k directories build and search cleanly`() {
        val paths = ArrayList<String>(50_000)
        for (domain in 0 until 50) {
            for (service in 0 until 100) {
                for (sub in 0 until 10) {
                    paths.add("domain-$domain/service-$service/module-$sub")
                }
            }
        }
        val tree = DirectoryTree.fromPaths(paths)
        assertTrue(tree.size >= 50_000)

        val result = CompactTreeBuilder.build(
            tree = tree,
            activeSelection = ConeSelectionState.fromRoots(setOf("domain-1/service-2")),
            pendingSelection = ConeSelectionState.fromRoots(setOf("domain-1/service-2")),
            searchQuery = "domain-42 service-99",
            compactMiddlePaths = true,
        )
        assertEquals(11, result.totalDirectMatches) // service-99 + its 10 modules
        assertEquals(1, result.roots.size)
        assertEquals("domain-42/service-99", result.roots.first().fullPath)
    }

    private fun collectPaths(nodes: List<DisplayTreeNode>): Set<String> {
        val out = LinkedHashSet<String>()
        fun walk(n: DisplayTreeNode) {
            out.add(n.fullPath)
            n.children.forEach(::walk)
        }
        nodes.forEach(::walk)
        return out
    }
}
