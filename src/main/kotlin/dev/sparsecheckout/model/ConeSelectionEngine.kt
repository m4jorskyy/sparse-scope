package dev.sparsecheckout.model

/**
 * Fast, immutable snapshot of selected `--cone` directory roots with O(depth) check-state lookups.
 */
class ConeSelectionState private constructor(
    val selectedRoots: Set<String>,
    private val indeterminateAncestors: Set<String>,
) {
    fun checkStateOf(path: String): CheckState {
        if (path in selectedRoots) return CheckState.CHECKED
        var ancestor = DirectoryTree.parentOf(path)
        while (ancestor.isNotEmpty()) {
            if (ancestor in selectedRoots) return CheckState.CHECKED
            ancestor = DirectoryTree.parentOf(ancestor)
        }
        return if (path in indeterminateAncestors) CheckState.INDETERMINATE else CheckState.UNCHECKED
    }

    fun isChecked(path: String): Boolean = checkStateOf(path) == CheckState.CHECKED

    fun isExplicitRoot(path: String): Boolean = path in selectedRoots

    fun coveringRootOf(path: String): String? {
        if (path in selectedRoots) return path
        var ancestor = DirectoryTree.parentOf(path)
        while (ancestor.isNotEmpty()) {
            if (ancestor in selectedRoots) return ancestor
            ancestor = DirectoryTree.parentOf(ancestor)
        }
        return null
    }

    companion object {
        val EMPTY = ConeSelectionState(emptySet(), emptySet())

        fun fromRoots(rawRoots: Set<String>): ConeSelectionState {
            val normalized = rawRoots
                .map(DirectoryTree::normalizePath)
                .filter { it.isNotEmpty() }
                .sortedBy { it.length }

            val canonical = LinkedHashSet<String>()
            for (path in normalized) {
                var covered = false
                var ancestor = DirectoryTree.parentOf(path)
                while (ancestor.isNotEmpty()) {
                    if (ancestor in canonical) {
                        covered = true
                        break
                    }
                    ancestor = DirectoryTree.parentOf(ancestor)
                }
                if (!covered) {
                    canonical.add(path)
                }
            }

            val indeterminate = HashSet<String>()
            for (root in canonical) {
                var ancestor = DirectoryTree.parentOf(root)
                while (ancestor.isNotEmpty()) {
                    indeterminate.add(ancestor)
                    ancestor = DirectoryTree.parentOf(ancestor)
                }
            }
            return ConeSelectionState(canonical, indeterminate)
        }
    }
}

/**
 * Pure domain engine implementing Git `--cone` selection semantics, including
 * automatic sibling expansion when unchecking a descendant of an included parent.
 */
object ConeSelectionEngine {

    fun normalize(roots: Set<String>): Set<String> = ConeSelectionState.fromRoots(roots).selectedRoots

    fun select(path: String, current: ConeSelectionState): ConeSelectionState {
        val normalized = DirectoryTree.normalizePath(path)
        if (normalized.isEmpty()) return current
        if (current.isChecked(normalized)) return current

        val next = LinkedHashSet<String>()
        for (existing in current.selectedRoots) {
            if (!DirectoryTree.isAncestor(normalized, existing)) {
                next.add(existing)
            }
        }
        next.add(normalized)
        return ConeSelectionState.fromRoots(next)
    }

    fun selectAll(paths: Iterable<String>, current: ConeSelectionState): ConeSelectionState {
        val combined = LinkedHashSet(current.selectedRoots)
        var changed = false
        for (raw in paths) {
            val normalized = DirectoryTree.normalizePath(raw)
            if (normalized.isNotEmpty() && !current.isChecked(normalized)) {
                if (combined.add(normalized)) {
                    changed = true
                }
            }
        }
        return if (changed) ConeSelectionState.fromRoots(combined) else current
    }

    fun deselect(path: String, current: ConeSelectionState, tree: DirectoryTree): ConeSelectionState {
        val normalized = DirectoryTree.normalizePath(path)
        if (normalized.isEmpty()) return current

        val coveringRoot = current.coveringRootOf(normalized)
        if (coveringRoot == normalized) {
            return ConeSelectionState.fromRoots(current.selectedRoots - normalized)
        }

        if (coveringRoot != null) {
            // Sibling expansion: replace covering ancestor with all siblings outside the excluded branch.
            val next = LinkedHashSet(current.selectedRoots)
            next.remove(coveringRoot)

            val chain = buildAncestorChain(coveringRoot, normalized)
            for (i in 0 until chain.lastIndex) {
                val parent = chain[i]
                val excludedChild = chain[i + 1]
                for (child in tree.childrenOf(parent)) {
                    if (child != excludedChild) {
                        next.add(child)
                    }
                }
            }
            return ConeSelectionState.fromRoots(next)
        }

        if (current.checkStateOf(normalized) == CheckState.INDETERMINATE) {
            val next = current.selectedRoots.filterNotTo(LinkedHashSet()) {
                DirectoryTree.isAncestor(normalized, it)
            }
            return ConeSelectionState.fromRoots(next)
        }

        return current
    }

    fun deselectAll(paths: Iterable<String>, current: ConeSelectionState, tree: DirectoryTree): ConeSelectionState {
        val canonicalTargets = normalize(paths.toSet())
        if (canonicalTargets.isEmpty()) return current
        var next = current
        for (path in canonicalTargets) {
            next = deselect(path, next, tree)
        }
        return next
    }

    fun applyGroupSelection(
        paths: Collection<String>,
        check: Boolean,
        current: ConeSelectionState,
        tree: DirectoryTree,
    ): ConeSelectionState {
        if (paths.isEmpty()) return current
        return if (check) {
            selectAll(paths, current)
        } else {
            deselectAll(paths, current, tree)
        }
    }

    /**
     * Resolves the contiguous slice of currently visible paths between [anchorPath] and [targetPath]
     * (inclusive, in either direction) for Shift+Click range selection.
     */
    fun resolveVisibleRange(
        visiblePaths: List<String>,
        anchorPath: String?,
        targetPath: String,
    ): List<String> {
        val targetIdx = visiblePaths.indexOf(targetPath)
        if (targetIdx < 0) return emptyList()
        val anchorIdx = if (anchorPath != null) visiblePaths.indexOf(anchorPath) else -1
        if (anchorIdx < 0) return listOf(targetPath)
        val from = minOf(anchorIdx, targetIdx)
        val to = maxOf(anchorIdx, targetIdx)
        return visiblePaths.subList(from, to + 1)
    }

    fun toggle(path: String, current: ConeSelectionState, tree: DirectoryTree): ConeSelectionState {
        return when (current.checkStateOf(path)) {
            CheckState.CHECKED -> deselect(path, current, tree)
            CheckState.UNCHECKED, CheckState.INDETERMINATE -> select(path, current)
        }
    }

    /**
     * Computes minimal effective added and removed directories between baseline and target cone sets.
     * For example, if baseline is {"services"} and user unchecks "services/orders" (expanding to
     * {"services/auth", "services/billing"}), removedPaths is {"services/orders"} and addedPaths is empty.
     */
    fun computeDiff(
        baseline: ConeSelectionState,
        target: ConeSelectionState,
        tree: DirectoryTree,
    ): SelectionDiff {
        if (baseline.selectedRoots == target.selectedRoots) {
            return SelectionDiff(
                targetConePaths = target.selectedRoots,
                addedPaths = emptySet(),
                removedPaths = emptySet(),
                isPurelyAdditive = false,
                addedConeRoots = emptySet(),
            )
        }

        val added = LinkedHashSet<String>()
        val removed = LinkedHashSet<String>()

        fun visit(path: String) {
            val wasChecked = baseline.isChecked(path)
            val isChecked = target.isChecked(path)

            when {
                wasChecked && isChecked -> return
                !wasChecked && isChecked -> {
                    val wasIndeterminate = baseline.checkStateOf(path) == CheckState.INDETERMINATE
                    if (!wasIndeterminate || !tree.hasChildren(path)) {
                        added.add(path)
                        return
                    }
                    // Some descendants were already checked; recurse to find only newly added subtrees.
                    for (child in tree.childrenOf(path)) {
                        visit(child)
                    }
                }
                wasChecked && !isChecked -> {
                    val isIndeterminate = target.checkStateOf(path) == CheckState.INDETERMINATE
                    if (!isIndeterminate || !tree.hasChildren(path)) {
                        removed.add(path)
                        return
                    }
                    // Sibling expansion case: recurse to find exact newly excluded subtrees.
                    for (child in tree.childrenOf(path)) {
                        visit(child)
                    }
                }
                else -> {
                    val wasIndeterminate = baseline.checkStateOf(path) == CheckState.INDETERMINATE
                    val isIndeterminate = target.checkStateOf(path) == CheckState.INDETERMINATE
                    if (wasIndeterminate || isIndeterminate) {
                        for (child in tree.childrenOf(path)) {
                            visit(child)
                        }
                    }
                }
            }
        }

        for (rootChild in tree.rootChildren()) {
            visit(rootChild)
        }

        // Preserve any paths not currently present in HEAD tree (e.g. stale cone rule being removed).
        for (baseRoot in baseline.selectedRoots) {
            if (!tree.contains(baseRoot) && !target.isChecked(baseRoot)) {
                removed.add(baseRoot)
            }
        }
        for (targetRoot in target.selectedRoots) {
            if (!tree.contains(targetRoot) && !baseline.isChecked(targetRoot)) {
                added.add(targetRoot)
            }
        }

        val isPurelyAdditive = removed.isEmpty() && added.isNotEmpty() &&
            baseline.selectedRoots.all { target.isChecked(it) }
        val addedConeRoots = if (isPurelyAdditive) {
            target.selectedRoots.filterTo(LinkedHashSet()) { it !in baseline.selectedRoots }
        } else {
            emptySet()
        }

        return SelectionDiff(
            targetConePaths = target.selectedRoots,
            addedPaths = added,
            removedPaths = removed,
            isPurelyAdditive = isPurelyAdditive,
            addedConeRoots = addedConeRoots,
        )
    }

    private fun buildAncestorChain(ancestor: String, descendant: String): List<String> {
        val result = ArrayList<String>()
        result.add(ancestor)
        var idx = ancestor.length
        while (idx < descendant.length) {
            val nextSlash = descendant.indexOf('/', idx + 1)
            if (nextSlash < 0) {
                result.add(descendant)
                break
            } else {
                result.add(descendant.substring(0, nextSlash))
                idx = nextSlash
            }
        }
        return result
    }
}
