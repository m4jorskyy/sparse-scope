package dev.sparsecheckout.search

import dev.sparsecheckout.model.CheckState
import dev.sparsecheckout.model.ConeSelectionState
import dev.sparsecheckout.model.DirectoryTree
import dev.sparsecheckout.model.StatusFilter

data class DisplayTreeNode(
    val fullPath: String,
    val displayLabel: String,
    val labelStartOffsetInFullPath: Int,
    val activeCheckState: CheckState,
    val pendingCheckState: CheckState,
    val isDirectMatch: Boolean,
    val highlightRangesInLabel: List<IntRange>,
    val children: List<DisplayTreeNode>,
) {
    val isPendingChange: Boolean
        get() = activeCheckState != pendingCheckState
}

data class CompactTreeResult(
    val roots: List<DisplayTreeNode>,
    val totalDirectMatches: Int,
    val directMatchPaths: Set<String>,
    val isFiltered: Boolean,
)

/**
 * Builds a filtered, compacted display tree from [DirectoryTree].
 *
 * Compaction rules ("Compact Middle Paths"):
 * - Unbranched single-child chains are collapsed into "a/b/c" labels when the intermediate node
 *   is not an explicit cone root, shares the same active/pending check state as its single child,
 *   and is not itself a distinct direct search hit with siblings.
 * - During active search, non-matched wrapper ancestors with only one visible child are also
 *   collapsed so deep monorepo matches stay readable in narrow side Tool Windows.
 */
object CompactTreeBuilder {

    fun build(
        tree: DirectoryTree,
        activeSelection: ConeSelectionState,
        pendingSelection: ConeSelectionState,
        statusFilter: StatusFilter = StatusFilter.ALL,
        searchQuery: String = "",
        compactMiddlePaths: Boolean = true,
    ): CompactTreeResult {
        if (tree.isEmpty) {
            return CompactTreeResult(
                roots = emptyList(),
                totalDirectMatches = 0,
                directMatchPaths = emptySet(),
                isFiltered = searchQuery.isNotBlank() || statusFilter != StatusFilter.ALL,
            )
        }

        val trimmedQuery = searchQuery.trim()
        val hasQuery = trimmedQuery.isNotEmpty()
        val matchesByPath = if (hasQuery) DirectorySearchMatcher.search(tree, trimmedQuery) else emptyMap()

        // Determine visibility bottom-up via memoized recursion.
        val visibleNodes = HashSet<String>()
        val directMatchedVisible = HashSet<String>()

        fun matchesStatus(path: String): Boolean {
            return when (statusFilter) {
                StatusFilter.ALL -> true
                StatusFilter.CHECKED_OUT -> activeSelection.isChecked(path)
                StatusFilter.EXCLUDED -> !activeSelection.isChecked(path)
            }
        }

        fun computeVisibility(path: String): Boolean {
            var anyChildVisible = false
            for (child in tree.childrenOf(path)) {
                if (computeVisibility(child)) {
                    anyChildVisible = true
                }
            }
            val selfStatusOk = matchesStatus(path)
            val selfDirectMatch = if (hasQuery) (path in matchesByPath && selfStatusOk) else selfStatusOk
            if (selfDirectMatch && hasQuery) {
                directMatchedVisible.add(path)
            }
            val visible = selfDirectMatch || anyChildVisible
            if (visible) {
                visibleNodes.add(path)
            }
            return visible
        }

        for (root in tree.rootChildren()) {
            computeVisibility(root)
        }

        fun buildNode(startPath: String): DisplayTreeNode {
            var currentPath = startPath
            val labelStart = DirectoryTree.parentOf(startPath).let { if (it.isEmpty()) 0 else it.length + 1 }

            if (compactMiddlePaths) {
                while (true) {
                    val visibleChildren = tree.childrenOf(currentPath).filter { it in visibleNodes }
                    if (visibleChildren.size != 1) break
                    val onlyChild = visibleChildren[0]

                    val canCompact = canCompactEdge(
                        parentPath = currentPath,
                        childPath = onlyChild,
                        tree = tree,
                        activeSelection = activeSelection,
                        pendingSelection = pendingSelection,
                        hasQuery = hasQuery,
                        directMatchedVisible = directMatchedVisible,
                    )
                    if (!canCompact) break
                    currentPath = onlyChild
                }
            }

            val finalChildren = tree.childrenOf(currentPath)
                .filter { it in visibleNodes }
                .map { buildNode(it) }

            val displayLabel = currentPath.substring(labelStart)
            val match = matchesByPath[currentPath]
            val highlightRanges = if (match != null) {
                extractHighlightRanges(match.matchedIndices, labelStart, currentPath.length)
            } else {
                emptyList()
            }

            return DisplayTreeNode(
                fullPath = currentPath,
                displayLabel = displayLabel,
                labelStartOffsetInFullPath = labelStart,
                activeCheckState = activeSelection.checkStateOf(currentPath),
                pendingCheckState = pendingSelection.checkStateOf(currentPath),
                isDirectMatch = currentPath in directMatchedVisible,
                highlightRangesInLabel = highlightRanges,
                children = finalChildren,
            )
        }

        val rootNodes = tree.rootChildren()
            .filter { it in visibleNodes }
            .map { buildNode(it) }

        return CompactTreeResult(
            roots = rootNodes,
            totalDirectMatches = if (hasQuery) directMatchedVisible.size else visibleNodes.size,
            directMatchPaths = if (hasQuery) directMatchedVisible else emptySet(),
            isFiltered = hasQuery || statusFilter != StatusFilter.ALL,
        )
    }

    private fun canCompactEdge(
        parentPath: String,
        childPath: String,
        tree: DirectoryTree,
        activeSelection: ConeSelectionState,
        pendingSelection: ConeSelectionState,
        hasQuery: Boolean,
        directMatchedVisible: Set<String>,
    ): Boolean {
        // Never swallow a node that is itself directly matched by search.
        if (hasQuery && parentPath in directMatchedVisible) return false
        // Never swallow an explicit cone rule boundary.
        if (activeSelection.isExplicitRoot(parentPath) || pendingSelection.isExplicitRoot(parentPath)) return false

        val sameActive = activeSelection.checkStateOf(parentPath) == activeSelection.checkStateOf(childPath)
        val samePending = pendingSelection.checkStateOf(parentPath) == pendingSelection.checkStateOf(childPath)

        // When browsing without a search query, only compact true single-child chains in the repository.
        if (!hasQuery) {
            return tree.childrenOf(parentPath).size == 1 && sameActive && samePending
        }

        // During search, also compact non-matched ancestor wrappers along a single visible branch
        // so deep monorepo matches stay shallow and readable in narrow Tool Windows.
        if (sameActive && samePending) return true
        if (parentPath !in directMatchedVisible) {
            return activeSelection.checkStateOf(parentPath) != CheckState.CHECKED &&
                pendingSelection.checkStateOf(parentPath) != CheckState.CHECKED
        }
        return false
    }

    private fun extractHighlightRanges(
        matchedIndices: IntArray,
        labelStart: Int,
        labelEndExclusive: Int,
    ): List<IntRange> {
        val ranges = ArrayList<IntRange>()
        var rangeStart = -1
        var prev = -1
        for (idx in matchedIndices) {
            if (idx < labelStart || idx >= labelEndExclusive) continue
            val rel = idx - labelStart
            if (rangeStart < 0) {
                rangeStart = rel
                prev = rel
            } else if (rel == prev + 1) {
                prev = rel
            } else {
                ranges.add(rangeStart..prev)
                rangeStart = rel
                prev = rel
            }
        }
        if (rangeStart >= 0) {
            ranges.add(rangeStart..prev)
        }
        return ranges
    }
}
