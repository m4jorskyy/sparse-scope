package dev.sparsecheckout.ui

import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.CommonDataKeys
import com.intellij.openapi.diagnostic.logger
import com.intellij.openapi.progress.ProgressIndicator
import com.intellij.openapi.progress.Task
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.openapi.project.Project
import com.intellij.openapi.vcs.VcsDataKeys
import com.intellij.openapi.vfs.VirtualFile
import dev.sparsecheckout.git.GitOutputParsers
import dev.sparsecheckout.git.GitSparseCheckoutService
import dev.sparsecheckout.git.SparseCheckoutProjectService
import dev.sparsecheckout.model.CheckState
import dev.sparsecheckout.model.ConeSelectionEngine
import dev.sparsecheckout.model.SparseRepoMode
import java.nio.file.Path

private val LOG = logger<AddToSparseCheckoutAction>()

/**
 * Context-menu action for adding one or more local directories (such as newly created folders
 * outside the active cone) directly to Git `--cone` sparse-checkout via `git sparse-checkout add`.
 */
class AddToSparseCheckoutAction : DumbAwareAction() {

    private data class RepoAddTarget(
        val repoRoot: Path,
        val paths: Set<String>,
        val isSingleIndeterminate: Boolean,
    )

    override fun getActionUpdateThread(): ActionUpdateThread = ActionUpdateThread.BGT

    override fun update(e: AnActionEvent) {
        val project = e.project
        if (project == null || project.isDisposed) {
            e.presentation.isEnabledAndVisible = false
            return
        }

        val dirs = resolveSelectedDirectories(e)
        if (dirs == null) {
            e.presentation.isEnabledAndVisible = false
            return
        }

        val targets = resolveTargets(project, dirs)
        if (targets.isNullOrEmpty()) {
            e.presentation.isEnabledAndVisible = false
            return
        }

        val totalCount = targets.sumOf { it.paths.size }
        e.presentation.isEnabledAndVisible = true
        e.presentation.text = when {
            totalCount == 1 && targets.single().isSingleIndeterminate ->
                "Add Entire Folder to Sparse Checkout"
            totalCount == 1 ->
                "Add to Sparse Checkout"
            else ->
                "Add $totalCount Folders to Sparse Checkout"
        }
    }

    override fun actionPerformed(e: AnActionEvent) {
        val project = e.project ?: return
        if (project.isDisposed) return
        val dirs = resolveSelectedDirectories(e) ?: return
        val targets = resolveTargets(project, dirs)
        if (targets.isNullOrEmpty()) return

        val totalCount = targets.sumOf { it.paths.size }
        val taskTitle = if (totalCount == 1) {
            "Adding '${targets.single().paths.single()}' to Sparse Checkout"
        } else {
            "Adding $totalCount Folders to Sparse Checkout"
        }

        val gitService = GitSparseCheckoutService.getInstance()
        val projectService = SparseCheckoutProjectService.getInstance(project)

        object : Task.Backgroundable(project, taskTitle, true) {
            override fun run(indicator: ProgressIndicator) {
                indicator.isIndeterminate = true
                val addedAll = ArrayList<String>()
                val warningLines = LinkedHashSet<String>()
                var alreadyIncludedRepos = 0
                var nonConeRepos = 0

                try {
                    for (target in targets) {
                        indicator.checkCanceled()
                        val liveState = gitService.readQuickSparseState(project, target.repoRoot)
                        if (liveState.mode != SparseRepoMode.CONE) {
                            projectService.updateCachedState(
                                target.repoRoot,
                                liveState.mode,
                                liveState.activeCone.selectedRoots,
                            )
                            nonConeRepos++
                            continue
                        }

                        val toAdd = ConeSelectionEngine.normalize(
                            target.paths.filterTo(LinkedHashSet()) { !liveState.activeCone.isChecked(it) }
                        )
                        if (toAdd.isEmpty()) {
                            projectService.updateCachedState(
                                target.repoRoot,
                                SparseRepoMode.CONE,
                                liveState.activeCone.selectedRoots,
                            )
                            alreadyIncludedRepos++
                            continue
                        }

                        val folderWord = if (toAdd.size == 1) "folder" else "folders"
                        indicator.text = "Running git sparse-checkout add (${toAdd.size} $folderWord)..."
                        val stderr = gitService.addDirectories(project, target.repoRoot, toAdd) { line ->
                            indicator.text2 = line
                        }

                        val updatedActive = gitService.listSparseCheckoutDirectories(project, target.repoRoot)
                        projectService.updateCachedState(target.repoRoot, SparseRepoMode.CONE, updatedActive)
                        projectService.refreshAfterSparseCheckout(
                            repoRoot = target.repoRoot,
                            addedPaths = toAdd,
                            notifyListeners = true,
                        )

                        addedAll.addAll(toAdd)
                        warningLines.addAll(GitOutputParsers.extractWarningLines(stderr))
                    }
                } catch (ex: Exception) {
                    projectService.notifyError(
                        "Sparse Checkout Failed",
                        ex.message ?: "Could not add selected folder(s) to sparse-checkout.",
                    )
                    return
                }

                if (addedAll.isNotEmpty()) {
                    val summary = when {
                        addedAll.size == 1 -> "Added '${addedAll.first()}' to sparse-checkout."
                        addedAll.size <= 3 -> "Added ${addedAll.size} folders to sparse-checkout: ${addedAll.joinToString(", ")}."
                        else -> "Added ${addedAll.size} folders to sparse-checkout."
                    }
                    if (warningLines.isNotEmpty()) {
                        LOG.warn("git sparse-checkout add reported warnings: ${warningLines.joinToString(" | ")}")
                        projectService.notifyWarning(
                            "Sparse Checkout Updated with Warnings",
                            formatWithWarnings(summary, warningLines.toList()),
                        )
                    } else {
                        projectService.notifyInfo("Sparse Checkout Updated", summary)
                    }
                } else if (alreadyIncludedRepos > 0) {
                    projectService.notifyInfo(
                        "Sparse Checkout",
                        "Selected folder(s) are already included in sparse-checkout.",
                    )
                } else if (nonConeRepos > 0) {
                    projectService.notifyWarning(
                        "Sparse Checkout Not Active",
                        "Repository is not currently in --cone sparse-checkout mode.",
                    )
                }
            }
        }.queue()
    }

    private fun resolveSelectedDirectories(e: AnActionEvent): List<VirtualFile>? {
        val rawFiles: List<VirtualFile> = e.getData(CommonDataKeys.VIRTUAL_FILE_ARRAY)?.toList()
            ?.takeIf { it.isNotEmpty() }
            ?: e.getData(CommonDataKeys.VIRTUAL_FILE)?.let { listOf(it) }
            ?: e.getData(VcsDataKeys.FILE_PATHS)?.mapNotNull { it.virtualFile }?.takeIf { it.isNotEmpty() }
            ?: return null

        val distinct = rawFiles.distinct()
        if (distinct.isEmpty()) return null
        if (distinct.any { !it.isDirectory || !it.isInLocalFileSystem }) return null
        return distinct
    }

    private fun resolveTargets(project: Project, dirs: List<VirtualFile>): List<RepoAddTarget>? {
        val projectService = SparseCheckoutProjectService.getInstance(project)
        val grouped = LinkedHashMap<Path, LinkedHashSet<String>>()

        for (dir in dirs) {
            val (repo, relPath) = projectService.findEnclosingRepository(dir) ?: return null
            val repoRoot = repo.root.toNioPath()
            grouped.computeIfAbsent(repoRoot) { LinkedHashSet() }.add(relPath)
        }

        val targets = ArrayList<RepoAddTarget>()
        for ((repoRoot, relPaths) in grouped) {
            val state = projectService.getQuickSparseState(repoRoot)
            if (state.mode != SparseRepoMode.CONE) continue

            val uncovered = relPaths.filterTo(LinkedHashSet()) { !state.activeCone.isChecked(it) }
            val canonical = ConeSelectionEngine.normalize(uncovered)
            if (canonical.isEmpty()) continue

            val singleIndeterminate = canonical.size == 1 &&
                state.activeCone.checkStateOf(canonical.first()) == CheckState.INDETERMINATE
            targets.add(RepoAddTarget(repoRoot, canonical, singleIndeterminate))
        }
        return targets
    }

    private fun formatWithWarnings(summary: String, warnings: List<String>): String {
        val preview = warnings.take(3).joinToString("\n")
        val more = if (warnings.size > 3) "\n(+${warnings.size - 3} more warnings — see idea.log)" else ""
        return "$summary\n$preview$more"
    }
}
