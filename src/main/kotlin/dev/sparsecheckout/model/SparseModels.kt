package dev.sparsecheckout.model

import java.nio.file.Path

enum class PartialCloneFilter(val displayName: String, val cliValue: String?) {
    BLOB_NONE("Blobless (--filter=blob:none, recommended)", "blob:none"),
    TREE_ZERO("Treeless (--filter=tree:0)", "tree:0"),
    NONE("Full clone (no --filter)", null);

    override fun toString(): String = displayName
}

data class SparseCloneOptions(
    val repositoryUrl: String,
    val parentDirectory: Path,
    val directoryName: String,
    val filter: PartialCloneFilter = PartialCloneFilter.BLOB_NONE,
    val branch: String? = null,
    val depth: Int? = null,
) {
    val targetDirectory: Path
        get() = parentDirectory.resolve(directoryName)
}

enum class SparseRepoMode {
    DISABLED,
    CONE,
    NON_CONE,
    EMPTY_REPO,
}

enum class CheckState {
    UNCHECKED,
    INDETERMINATE,
    CHECKED,
}

enum class StatusFilter(val displayName: String) {
    ALL("All"),
    CHECKED_OUT("Checked-out"),
    EXCLUDED("Excluded"),
}

data class SparseRepoSnapshot(
    val repoRoot: Path,
    val branchName: String?,
    val treeSha: String?,
    val mode: SparseRepoMode,
    val directoryTree: DirectoryTree,
    val activeConePaths: Set<String>,
)

/**
 * Lightweight sparse-checkout state for instant context-menu availability checks
 * without requiring a full `git ls-tree` snapshot.
 */
data class QuickSparseState(
    val mode: SparseRepoMode,
    val activeCone: ConeSelectionState,
) {
    companion object {
        val DISABLED = QuickSparseState(SparseRepoMode.DISABLED, ConeSelectionState.EMPTY)
        val NON_CONE = QuickSparseState(SparseRepoMode.NON_CONE, ConeSelectionState.EMPTY)
    }
}

data class DirtyFileEntry(
    val statusCode: String,
    val path: String,
    val isUntracked: Boolean,
)

data class DirtyRemovalCheck(
    val trackedDirtyFiles: List<DirtyFileEntry>,
    val untrackedFiles: List<DirtyFileEntry>,
) {
    val hasTrackedChanges: Boolean get() = trackedDirtyFiles.isNotEmpty()
    val hasUntrackedFiles: Boolean get() = untrackedFiles.isNotEmpty()

    companion object {
        val CLEAN = DirtyRemovalCheck(emptyList(), emptyList())
    }
}

data class SelectionDiff(
    val targetConePaths: Set<String>,
    val addedPaths: Set<String>,
    val removedPaths: Set<String>,
    val isPurelyAdditive: Boolean,
    val addedConeRoots: Set<String> = addedPaths,
) {
    val hasChanges: Boolean get() = addedPaths.isNotEmpty() || removedPaths.isNotEmpty()
}

data class CloneMetadataResult(
    val targetDirectory: Path,
    val usedFilter: PartialCloneFilter,
    val fellBackFromFilter: Boolean,
    val directoryTree: DirectoryTree,
)
