package dev.sparsecheckout.search

import dev.sparsecheckout.model.CheckState
import dev.sparsecheckout.model.ConeSelectionEngine
import dev.sparsecheckout.model.ConeSelectionState
import dev.sparsecheckout.model.DirectoryTree
import dev.sparsecheckout.model.StatusFilter
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

class DirectorySearchAndCompactTreeTest {

    @Test
    fun `matcher supports path fragments, multiple OR terms, quotes, and word-boundary subsequence`() {
        val path = "backend/services/order-service/api"

        val frag = DirectorySearchMatcher.match(path, "services/order")
        assertNotNull(frag)
        assertTrue(frag!!.matchedIndices.isNotEmpty())

        val subseq = DirectorySearchMatcher.match("services/order-service", "ordsvc")
        assertNotNull(subseq)
        assertEquals(6, subseq!!.matchedIndices.size)

        // Word-boundary anchor avoids noisy false positives like "auth" matching "default-handler"
        assertNull(DirectorySearchMatcher.match("services/default-handler", "auth"))

        assertNull(DirectorySearchMatcher.match(path, "billing"))
        assertEquals(
            listOf("billing", "orders", "auth"),
            DirectorySearchMatcher.parseTerms("billing, orders; auth"),
        )
        assertEquals(
            listOf("shared utils", "billing"),
            DirectorySearchMatcher.parseTerms("\"shared utils\" billing"),
        )
    }

    @Test
    fun `multi-folder search works with space, comma, and semicolon separators`() {
        val tree = DirectoryTree.fromPaths(
            listOf(
                "services/auth",
                "services/billing",
                "services/orders",
                "services/notifications",
                "libs/common",
                "libs/shared utils",
            )
        )

        for (query in listOf(
            "auth billing common",
            "auth, billing, common",
            "auth; billing; common",
            "services/auth, services/billing; libs/common,",
        )) {
            val result = CompactTreeBuilder.build(
                tree = tree,
                activeSelection = ConeSelectionState.EMPTY,
                pendingSelection = ConeSelectionState.EMPTY,
                searchQuery = query,
                compactMiddlePaths = true,
            )
            assertEquals(
                setOf("services/auth", "services/billing", "libs/common"),
                result.directMatchPaths,
                "Failed for query: $query",
            )
            assertEquals(3, result.totalDirectMatches, "Failed count for query: $query")
        }

        // Quoted folder name with space combined with another term
        val quoted = CompactTreeBuilder.build(
            tree = tree,
            activeSelection = ConeSelectionState.EMPTY,
            pendingSelection = ConeSelectionState.EMPTY,
            searchQuery = "\"shared utils\" orders",
            compactMiddlePaths = true,
        )
        assertEquals(setOf("libs/shared utils", "services/orders"), quoted.directMatchPaths)
    }

    @Test
    fun `selecting multi-folder matches collapses descendants into minimal cone set`() {
        val tree = DirectoryTree.fromPaths(
            listOf(
                "services/billing/api",
                "services/billing/core",
                "services/orders/api",
                "services/auth",
            )
        )
        val result = CompactTreeBuilder.build(
            tree = tree,
            activeSelection = ConeSelectionState.EMPTY,
            pendingSelection = ConeSelectionState.EMPTY,
            searchQuery = "billing, orders",
        )
        val minimal = ConeSelectionEngine.normalize(result.directMatchPaths)
        assertEquals(setOf("services/billing", "services/orders"), minimal)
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
    fun `handles 50k directories build and multi-folder search cleanly`() {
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
            searchQuery = "domain-42/service-99, domain-7/service-88",
            compactMiddlePaths = true,
        )
        assertEquals(22, result.totalDirectMatches) // 2 services + 10 modules each
        assertEquals(2, result.roots.size)
        assertEquals(
            setOf("domain-42/service-99", "domain-7/service-88"),
            result.roots.map { it.fullPath }.toSet(),
        )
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
