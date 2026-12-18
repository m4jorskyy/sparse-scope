package dev.sparsecheckout.ui

import com.intellij.icons.AllIcons
import com.intellij.openapi.Disposable
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.diagnostic.logger
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.progress.ProgressIndicator
import com.intellij.openapi.progress.Task
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.ComboBox
import com.intellij.openapi.vfs.VirtualFileManager
import com.intellij.ui.ColoredListCellRenderer
import com.intellij.ui.JBColor
import com.intellij.ui.components.JBLabel
import com.intellij.util.ui.AsyncProcessIcon
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import dev.sparsecheckout.clone.SparseCloneWorkflow
import dev.sparsecheckout.git.GitOutputParsers
import dev.sparsecheckout.git.GitSparseCheckoutService
import dev.sparsecheckout.git.SparseCheckoutProjectService
import dev.sparsecheckout.model.*
import git4idea.repo.GitRepository
import java.awt.*
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicLong
import javax.swing.*

private val LOG = logger<SparseCheckoutToolWindowPanel>()

/**
 * Main Tool Window panel for browsing excluded folders, searching via Ctrl+F,
 * adding folders with 1 click, and applying batched add/remove changes.
 */
class SparseCheckoutToolWindowPanel(
    private val project: Project,
    parentDisposable: Disposable,
) : JPanel(BorderLayout()), Disposable {

    companion object {
        private const val CARD_LOADING = "loading"
        private const val CARD_NO_REPO = "no_repo"
        private const val CARD_EMPTY_REPO = "empty_repo"
        private const val CARD_DISABLED = "disabled"
        private const val CARD_NON_CONE = "non_cone"
        private const val CARD_CONE = "cone"
        private const val CARD_ERROR = "error"
    }

    private val gitService = GitSparseCheckoutService.getInstance()
    private val projectService = SparseCheckoutProjectService.getInstance(project)

    private val repoComboModel = DefaultComboBoxModel<GitRepository>()
    private val repoComboBox = ComboBox(repoComboModel)
    private val repoSelectorWrapper = JPanel(BorderLayout(JBUI.scale(6), 0))
    private val branchInfoLabel = JBLabel()
    private val refreshButton = JButton(AllIcons.Actions.Refresh)

    private val cardLayout = CardLayout()
    private val cardPanel = JPanel(cardLayout)

    private val loadingIcon = AsyncProcessIcon("Loading sparse-checkout state")
    private val errorLabel = JBLabel()

    private val treePanel: SparseDirectoryTreePanel
    private val applyBar = JPanel(BorderLayout(JBUI.scale(8), 0))
    private val diffSummaryLabel = JBLabel()
    private val resetButton = JButton("Reset")
    private val applyButton = JButton("Apply")

    private var currentRepoRoot: Path? = null
    private var currentSnapshot: SparseRepoSnapshot? = null
    private var currentCard: String = CARD_LOADING
    private var suppressRepoComboEvents = false
    private var mutationInProgress = false
    private val snapshotGeneration = AtomicLong(0L)

    init {
        com.intellij.openapi.util.Disposer.register(parentDisposable, this)
        com.intellij.openapi.util.Disposer.register(this, loadingIcon)

        treePanel = SparseDirectoryTreePanel(
            parentDisposable = this,
            showStatusFilters = true,
            onQuickAdd = { dir -> handleQuickAdd(dir) },
            onSelectionChanged = { diff -> updateApplyBar(diff) },
        )

        add(buildHeaderPanel(), BorderLayout.NORTH)
        add(buildCardPanel(), BorderLayout.CENTER)

        projectService.addChangeListener(this) {
            reloadRepositoriesAndState(keepPendingIfSameRepo = true, showLoadingCard = false)
        }

        reloadRepositoriesAndState(keepPendingIfSameRepo = false, showLoadingCard = true)
    }

    private fun buildHeaderPanel(): JComponent {
        val header = JPanel()
        header.layout = BoxLayout(header, BoxLayout.Y_AXIS)
        header.border = JBUI.Borders.compound(
            JBUI.Borders.customLine(JBColor.border(), 0, 0, 1, 0),
            JBUI.Borders.empty(6, 8),
        )

        repoComboBox.renderer = object : ColoredListCellRenderer<GitRepository>() {
            override fun customizeCellRenderer(
                list: JList<out GitRepository>,
                value: GitRepository?,
                index: Int,
                selected: Boolean,
                hasFocus: Boolean,
            ) {
                append(value?.root?.name.orEmpty())
            }
        }
        repoComboBox.addActionListener {
            if (!suppressRepoComboEvents) {
                val selected = repoComboBox.selectedItem as? GitRepository
                if (selected != null && selected.root.toNioPath() != currentRepoRoot) {
                    currentRepoRoot = selected.root.toNioPath()
                    loadCurrentRepoSnapshot(keepPending = false, showLoadingCard = true)
                }
            }
        }
        repoSelectorWrapper.border = JBUI.Borders.emptyBottom(4)
        repoSelectorWrapper.add(JBLabel("Repository:"), BorderLayout.WEST)
        repoSelectorWrapper.add(repoComboBox, BorderLayout.CENTER)
        repoSelectorWrapper.isVisible = false
        header.add(repoSelectorWrapper)

        val infoRow = JPanel(BorderLayout(JBUI.scale(6), 0))
        branchInfoLabel.foreground = UIUtil.getContextHelpForeground()
        branchInfoLabel.font = JBUI.Fonts.smallFont()
        infoRow.add(branchInfoLabel, BorderLayout.CENTER)

        refreshButton.toolTipText = "Refresh repository directory tree and sparse-checkout state"
        refreshButton.isFocusable = false
        refreshButton.putClientProperty("JButton.buttonType", "borderless")
        refreshButton.margin = JBUI.insets(2)
        refreshButton.addActionListener {
            reloadRepositoriesAndState(keepPendingIfSameRepo = false, showLoadingCard = currentSnapshot == null)
        }
        infoRow.add(refreshButton, BorderLayout.EAST)

        header.add(infoRow)
        return header
    }

    private fun buildCardPanel(): JComponent {
        cardPanel.add(buildLoadingCard(), CARD_LOADING)
        cardPanel.add(buildNoRepoCard(), CARD_NO_REPO)
        cardPanel.add(buildEmptyRepoCard(), CARD_EMPTY_REPO)
        cardPanel.add(buildDisabledCard(), CARD_DISABLED)
        cardPanel.add(buildNonConeCard(), CARD_NON_CONE)
        cardPanel.add(buildConeCard(), CARD_CONE)
        cardPanel.add(buildErrorCard(), CARD_ERROR)
        return cardPanel
    }

    private fun buildLoadingCard(): JComponent {
        val p = JPanel(GridBagLayout())
        val inner = JPanel(FlowLayout(FlowLayout.CENTER, JBUI.scale(8), 0))
        inner.add(loadingIcon)
        inner.add(JBLabel("Inspecting repository sparse-checkout state..."))
        p.add(inner)
        return p
    }

    private fun buildNoRepoCard(): JComponent {
        return buildCenteredMessageCard(
            title = "No Git repository found",
            description = "Open a Git project or clone a repository using sparse-checkout.",
            primaryText = "Clone with Sparse Checkout...",
            primaryAction = { SparseCloneWorkflow.showStandaloneCloneDialog(project) },
        )
    }

    private fun buildEmptyRepoCard(): JComponent {
        return buildCenteredMessageCard(
            title = "Repository has no commits yet",
            description = "Create or fetch an initial commit before configuring sparse-checkout folders.",
        )
    }

    private fun buildDisabledCard(): JComponent {
        return buildCenteredMessageCard(
            title = "Sparse checkout is not enabled",
            description = "This repository currently checks out all files. You can enable --cone mode and choose which folders to keep materialized.",
            primaryText = "Enable Sparse Checkout...",
            primaryAction = { handleEnableSparseCheckout() },
        )
    }

    private fun buildNonConeCard(): JComponent {
        return buildCenteredMessageCard(
            title = "Non-cone sparse-checkout detected",
            description = "This plugin manages directory-based --cone mode only. You can inspect your existing rules file or convert the repository to --cone mode.",
            primaryText = "Convert to Cone Mode...",
            primaryAction = { handleConvertNonConeToCone() },
            secondaryText = "Open sparse-checkout file",
            secondaryAction = { openSparseCheckoutFileInEditor() },
        )
    }

    private fun buildErrorCard(): JComponent {
        val p = JPanel(GridBagLayout())
        val box = JPanel()
        box.layout = BoxLayout(box, BoxLayout.Y_AXIS)
        box.border = JBUI.Borders.empty(16)

        errorLabel.alignmentX = Component.CENTER_ALIGNMENT
        box.add(errorLabel)

        val retryBtn = JButton("Retry")
        retryBtn.alignmentX = Component.CENTER_ALIGNMENT
        retryBtn.addActionListener { loadCurrentRepoSnapshot(keepPending = false, showLoadingCard = true) }
        box.add(Box.createVerticalStrut(JBUI.scale(10)))
        box.add(retryBtn)

        p.add(box)
        return p
    }

    private fun buildConeCard(): JComponent {
        val panel = JPanel(BorderLayout())
        panel.add(treePanel, BorderLayout.CENTER)

        applyBar.border = JBUI.Borders.compound(
            JBUI.Borders.customLine(JBColor.border(), 1, 0, 0, 0),
            JBUI.Borders.empty(6, 8),
        )
        diffSummaryLabel.font = JBUI.Fonts.smallFont()
        applyBar.add(diffSummaryLabel, BorderLayout.CENTER)

        val buttons = JPanel(FlowLayout(FlowLayout.RIGHT, JBUI.scale(6), 0))
        resetButton.addActionListener { treePanel.resetPendingSelection() }
        applyButton.addActionListener { handleApplyBatchChanges() }
        buttons.add(resetButton)
        buttons.add(applyButton)
        applyBar.add(buttons, BorderLayout.EAST)
        applyBar.isVisible = false

        panel.add(applyBar, BorderLayout.SOUTH)
        return panel
    }

    private fun buildCenteredMessageCard(
        title: String,
        description: String,
        primaryText: String? = null,
        primaryAction: (() -> Unit)? = null,
        secondaryText: String? = null,
        secondaryAction: (() -> Unit)? = null,
    ): JComponent {
        val wrapper = JPanel(GridBagLayout())
        val content = JPanel()
        content.layout = BoxLayout(content, BoxLayout.Y_AXIS)
        content.border = JBUI.Borders.empty(20)
        content.maximumSize = Dimension(JBUI.scale(340), Int.MAX_VALUE)

        val titleLabel = JBLabel("<html><b>$title</b></html>")
        titleLabel.alignmentX = Component.CENTER_ALIGNMENT
        content.add(titleLabel)
        content.add(Box.createVerticalStrut(JBUI.scale(8)))

        val descLabel = JBLabel("<html><div style='text-align:center; width:260px;'>$description</div></html>")
        descLabel.foreground = UIUtil.getContextHelpForeground()
        descLabel.alignmentX = Component.CENTER_ALIGNMENT
        content.add(descLabel)

        if (primaryText != null && primaryAction != null) {
            content.add(Box.createVerticalStrut(JBUI.scale(14)))
            val primaryBtn = JButton(primaryText)
            primaryBtn.alignmentX = Component.CENTER_ALIGNMENT
            primaryBtn.addActionListener { primaryAction() }
            content.add(primaryBtn)
        }

        if (secondaryText != null && secondaryAction != null) {
            content.add(Box.createVerticalStrut(JBUI.scale(6)))
            val secondaryBtn = JButton(secondaryText)
            secondaryBtn.alignmentX = Component.CENTER_ALIGNMENT
            secondaryBtn.addActionListener { secondaryAction() }
            content.add(secondaryBtn)
        }

        wrapper.add(content)
        return wrapper
    }

    private fun showCard(cardName: String) {
        currentCard = cardName
        cardLayout.show(cardPanel, cardName)
    }

    private fun cardForMode(mode: SparseRepoMode): String = when (mode) {
        SparseRepoMode.EMPTY_REPO -> CARD_EMPTY_REPO
        SparseRepoMode.DISABLED -> CARD_DISABLED
        SparseRepoMode.NON_CONE -> CARD_NON_CONE
        SparseRepoMode.CONE -> CARD_CONE
    }

    private fun reloadRepositoriesAndState(
        keepPendingIfSameRepo: Boolean,
        showLoadingCard: Boolean = false,
    ) {
        val repos = projectService.getGitRepositories()
        suppressRepoComboEvents = true
        try {
            repoComboModel.removeAllElements()
            repos.forEach { repoComboModel.addElement(it) }
            repoSelectorWrapper.isVisible = repos.size > 1

            if (repos.isEmpty()) {
                currentRepoRoot = null
                currentSnapshot = null
                branchInfoLabel.text = "No Git repository"
                showCard(CARD_NO_REPO)
                return
            }

            val selected = repos.firstOrNull { it.root.toNioPath() == currentRepoRoot } ?: repos.first()
            repoComboBox.selectedItem = selected
            currentRepoRoot = selected.root.toNioPath()
        } finally {
            suppressRepoComboEvents = false
        }

        loadCurrentRepoSnapshot(keepPending = keepPendingIfSameRepo, showLoadingCard = showLoadingCard)
    }

    private fun loadCurrentRepoSnapshot(
        keepPending: Boolean = false,
        showLoadingCard: Boolean = false,
    ) {
        val repoRoot = currentRepoRoot ?: return
        val generation = snapshotGeneration.incrementAndGet()
        val previousSnapshot = currentSnapshot
        val previousPending = if (keepPending && previousSnapshot?.repoRoot == repoRoot) {
            treePanel.getPendingRoots()
        } else {
            null
        }

        val shouldShowLoading = showLoadingCard || previousSnapshot == null || previousSnapshot.repoRoot != repoRoot
        if (shouldShowLoading) {
            loadingIcon.resume()
            showCard(CARD_LOADING)
        }

        ApplicationManager.getApplication().executeOnPooledThread {
            try {
                val snapshot = gitService.inspectRepository(project, repoRoot)
                ApplicationManager.getApplication().invokeLater {
                    if (project.isDisposed || currentRepoRoot != repoRoot || snapshotGeneration.get() != generation) {
                        return@invokeLater
                    }
                    loadingIcon.suspend()
                    applySnapshot(snapshot, previousPending)
                }
            } catch (e: Exception) {
                ApplicationManager.getApplication().invokeLater {
                    if (project.isDisposed || currentRepoRoot != repoRoot || snapshotGeneration.get() != generation) {
                        return@invokeLater
                    }
                    loadingIcon.suspend()
                    errorLabel.text = "<html><div style='width:260px;text-align:center;'>${e.message ?: "Failed to read repository state"}</div></html>"
                    showCard(CARD_ERROR)
                }
            }
        }
    }

    private fun isSameSnapshotState(a: SparseRepoSnapshot?, b: SparseRepoSnapshot): Boolean {
        if (a == null) return false
        return a.repoRoot == b.repoRoot &&
            a.branchName == b.branchName &&
            a.treeSha == b.treeSha &&
            a.mode == b.mode &&
            a.activeConePaths == b.activeConePaths
    }

    private fun applySnapshot(snapshot: SparseRepoSnapshot, previousPending: Set<String>?) {
        projectService.updateCachedState(snapshot.repoRoot, snapshot.mode, snapshot.activeConePaths)
        val previous = currentSnapshot
        val unchanged = isSameSnapshotState(previous, snapshot) && currentCard == cardForMode(snapshot.mode)
        if (unchanged && (previousPending != null || !treePanel.getCurrentDiff().hasChanges)) {
            return
        }

        currentSnapshot = snapshot
        val branchPart = snapshot.branchName?.let { "Branch: $it" } ?: "Detached HEAD"

        when (snapshot.mode) {
            SparseRepoMode.EMPTY_REPO -> {
                branchInfoLabel.text = branchPart
                showCard(CARD_EMPTY_REPO)
            }
            SparseRepoMode.DISABLED -> {
                branchInfoLabel.text = "$branchPart • Full checkout"
                showCard(CARD_DISABLED)
            }
            SparseRepoMode.NON_CONE -> {
                branchInfoLabel.text = "$branchPart • Non-cone mode"
                showCard(CARD_NON_CONE)
            }
            SparseRepoMode.CONE -> {
                updateConeHeader(branchPart, snapshot.activeConePaths.size)
                val nextPending = if (previousPending != null && previous?.activeConePaths == snapshot.activeConePaths) {
                    previousPending
                } else {
                    snapshot.activeConePaths
                }
                treePanel.setData(
                    tree = snapshot.directoryTree,
                    activeRoots = snapshot.activeConePaths,
                    pendingRoots = nextPending,
                    clearSearch = false,
                )
                showCard(CARD_CONE)
            }
        }
    }

    private fun applyUpdatedActivePaths(repoRoot: Path, updatedActivePaths: Set<String>) {
        val normalized = ConeSelectionEngine.normalize(updatedActivePaths)
        projectService.updateCachedState(repoRoot, SparseRepoMode.CONE, normalized)
        ApplicationManager.getApplication().invokeLater {
            if (project.isDisposed || currentRepoRoot != repoRoot) return@invokeLater
            val existing = currentSnapshot ?: return@invokeLater
            if (existing.repoRoot != repoRoot || existing.mode != SparseRepoMode.CONE) return@invokeLater
            val updated = existing.copy(activeConePaths = normalized)
            currentSnapshot = updated
            val branchPart = updated.branchName?.let { "Branch: $it" } ?: "Detached HEAD"
            updateConeHeader(branchPart, normalized.size)
            treePanel.setData(
                tree = updated.directoryTree,
                activeRoots = normalized,
                pendingRoots = normalized,
                clearSearch = false,
            )
            showCard(CARD_CONE)
        }
    }

    private fun updateConeHeader(branchPart: String, ruleCount: Int) {
        val label = if (ruleCount == 0) "Root files only" else "$ruleCount cone ${if (ruleCount == 1) "rule" else "rules"}"
        branchInfoLabel.text = "$branchPart • $label"
    }

    private fun setMutationInProgress(inProgress: Boolean) {
        ApplicationManager.getApplication().invokeLater {
            if (project.isDisposed) return@invokeLater
            mutationInProgress = inProgress
            applyButton.isEnabled = !inProgress
            resetButton.isEnabled = !inProgress
        }
    }

    private fun updateApplyBar(diff: SelectionDiff) {
        if (!diff.hasChanges) {
            applyBar.isVisible = false
            return
        }
        val parts = ArrayList<String>()
        if (diff.addedPaths.isNotEmpty()) {
            if (diff.isPurelyAdditive && diff.addedConeRoots.isNotEmpty() && diff.addedConeRoots.size < diff.addedPaths.size) {
                val roots = diff.addedConeRoots.size
                parts.add("+$roots ${if (roots == 1) "folder" else "folders"} (${diff.addedPaths.size} subdirs)")
            } else {
                parts.add("+${diff.addedPaths.size} add")
            }
        }
        if (diff.removedPaths.isNotEmpty()) parts.add("-${diff.removedPaths.size} remove")
        diffSummaryLabel.text = "Pending: ${parts.joinToString(", ")}"
        applyButton.isEnabled = !mutationInProgress
        resetButton.isEnabled = !mutationInProgress
        applyBar.isVisible = true
    }

    private fun handleQuickAdd(directory: String) {
        val repoRoot = currentRepoRoot ?: return
        val snapshot = currentSnapshot ?: return
        if (snapshot.mode != SparseRepoMode.CONE) return

        object : Task.Backgroundable(project, "Adding '$directory' to Sparse Checkout", true) {
            override fun run(indicator: ProgressIndicator) {
                indicator.isIndeterminate = true
                indicator.text = "Running git sparse-checkout add $directory..."
                try {
                    val stderr = gitService.addSingleDirectory(project, repoRoot, directory) { line ->
                        indicator.text2 = line
                    }
                    val updatedActive = gitService.listSparseCheckoutDirectories(project, repoRoot)
                    applyUpdatedActivePaths(repoRoot, updatedActive)
                    projectService.refreshAfterSparseCheckout(
                        repoRoot = repoRoot,
                        addedPaths = listOf(directory),
                        notifyListeners = false,
                    )
                    val warnings = GitOutputParsers.extractWarningLines(stderr)
                    val summary = "Added '$directory' to sparse-checkout set."
                    if (warnings.isNotEmpty()) {
                        LOG.warn("git sparse-checkout add '$directory' reported warnings: ${warnings.joinToString(" | ")}")
                        val preview = warnings.take(3).joinToString("\n")
                        val more = if (warnings.size > 3) "\n(+${warnings.size - 3} more warnings — see idea.log)" else ""
                        projectService.notifyWarning("Sparse Checkout Updated with Warnings", "$summary\n$preview$more")
                    } else {
                        projectService.notifyInfo("Sparse Checkout Updated", summary)
                    }
                } catch (e: Exception) {
                    projectService.notifyError(
                        "Sparse Checkout Failed",
                        e.message ?: "Could not add '$directory'.",
                    )
                }
            }
        }.queue()
    }

    private fun handleApplyBatchChanges() {
        val repoRoot = currentRepoRoot ?: return
        if (mutationInProgress) return
        val diff = treePanel.getCurrentDiff()
        if (!diff.hasChanges) return

        setMutationInProgress(true)
        val effectiveAdded = if (diff.isPurelyAdditive && diff.addedConeRoots.isNotEmpty()) {
            diff.addedConeRoots
        } else {
            diff.addedPaths
        }
        val progressMessage = if (diff.isPurelyAdditive && diff.addedConeRoots.isNotEmpty()) {
            val count = diff.addedConeRoots.size
            "Running git sparse-checkout add ($count ${if (count == 1) "folder" else "folders"})..."
        } else {
            val count = diff.targetConePaths.size
            "Running git sparse-checkout set ($count ${if (count == 1) "folder" else "folders"})..."
        }

        runWithDirtyCheck(
            repoRoot = repoRoot,
            removedDirs = diff.removedPaths,
            taskTitle = "Updating Sparse Checkout",
            onCancelOrFinish = { setMutationInProgress(false) },
        ) { indicator ->
            indicator.text = progressMessage
            val stderr = gitService.applySelection(project, repoRoot, diff) { line ->
                indicator.text2 = line
            }
            val updatedActive = gitService.listSparseCheckoutDirectories(project, repoRoot)
            applyUpdatedActivePaths(repoRoot, updatedActive)
            projectService.refreshAfterSparseCheckout(
                repoRoot = repoRoot,
                addedPaths = effectiveAdded,
                removedPaths = diff.removedPaths,
                notifyListeners = false,
            )
            notifyPostApplyResult(repoRoot, effectiveAdded, diff.removedPaths, stderr)
        }
    }

    private fun handleEnableSparseCheckout() {
        val snapshot = currentSnapshot ?: return
        val repoRoot = snapshot.repoRoot
        val dialog = SparseFolderSelectionDialog(
            project = project,
            dialogTitle = "Enable Sparse Checkout (--cone)",
            headerSubtitle = "Select the folders to keep checked out in '${repoRoot.fileName}'.",
            okButtonText = "Enable Sparse Checkout",
            directoryTree = snapshot.directoryTree,
            initialSelectedRoots = emptySet(),
        )
        if (!dialog.showAndGet()) return

        val selected = dialog.getSelectedDirectories()
        val allTopLevel = ConeSelectionState.fromRoots(snapshot.directoryTree.rootChildren().toSet())
        val targetState = ConeSelectionState.fromRoots(selected)
        val diff = ConeSelectionEngine.computeDiff(allTopLevel, targetState, snapshot.directoryTree)

        runWithDirtyCheck(
            repoRoot = repoRoot,
            removedDirs = diff.removedPaths,
            taskTitle = "Enabling Sparse Checkout",
        ) { indicator ->
            val stderr = gitService.enableSparseCheckout(project, repoRoot, selected) { line ->
                indicator.text2 = line
            }
            projectService.refreshAfterSparseCheckout(repoRoot)
            notifyPostApplyResult(repoRoot, selected, diff.removedPaths, stderr)
        }
    }

    private fun handleConvertNonConeToCone() {
        val snapshot = currentSnapshot ?: return
        val repoRoot = snapshot.repoRoot
        val dialog = SparseFolderSelectionDialog(
            project = project,
            dialogTitle = "Convert to Sparse Checkout (--cone)",
            headerSubtitle = "Select the folders to keep in --cone mode for '${repoRoot.fileName}'.",
            okButtonText = "Convert to Cone Mode",
            directoryTree = snapshot.directoryTree,
            initialSelectedRoots = emptySet(),
        )
        if (!dialog.showAndGet()) return

        val selected = dialog.getSelectedDirectories()
        val allTopLevel = ConeSelectionState.fromRoots(snapshot.directoryTree.rootChildren().toSet())
        val targetState = ConeSelectionState.fromRoots(selected)
        val diff = ConeSelectionEngine.computeDiff(allTopLevel, targetState, snapshot.directoryTree)

        runWithDirtyCheck(
            repoRoot = repoRoot,
            removedDirs = diff.removedPaths,
            taskTitle = "Converting Sparse Checkout to Cone Mode",
        ) { indicator ->
            val stderr = gitService.convertNonConeToCone(project, repoRoot, selected) { line ->
                indicator.text2 = line
            }
            projectService.refreshAfterSparseCheckout(repoRoot)
            notifyPostApplyResult(repoRoot, selected, diff.removedPaths, stderr)
        }
    }

    private fun openSparseCheckoutFileInEditor() {
        val repoRoot = currentRepoRoot ?: return
        ApplicationManager.getApplication().executeOnPooledThread {
            val path = gitService.resolveSparseCheckoutFile(project, repoRoot) ?: return@executeOnPooledThread
            val vf = VirtualFileManager.getInstance().refreshAndFindFileByNioPath(path) ?: return@executeOnPooledThread
            ApplicationManager.getApplication().invokeLater {
                if (!project.isDisposed) {
                    FileEditorManager.getInstance(project).openFile(vf, true)
                }
            }
        }
    }

    private fun runWithDirtyCheck(
        repoRoot: Path,
        removedDirs: Set<String>,
        taskTitle: String,
        onCancelOrFinish: () -> Unit = {},
        action: (ProgressIndicator) -> Unit,
    ) {
        if (removedDirs.isEmpty()) {
            executeBackgroundSparseTask(taskTitle, onCancelOrFinish, action)
            return
        }

        object : Task.Backgroundable(project, "Checking Local Changes Before Removal", true) {
            override fun run(indicator: ProgressIndicator) {
                indicator.isIndeterminate = true
                val dirtyCheck = try {
                    gitService.checkDirtyBeforeRemoval(project, repoRoot, removedDirs)
                } catch (e: Exception) {
                    onCancelOrFinish()
                    projectService.notifyError("Status Check Failed", e.message ?: "Could not inspect git status.")
                    return
                }

                if (dirtyCheck.hasTrackedChanges || dirtyCheck.hasUntrackedFiles) {
                    ApplicationManager.getApplication().invokeLater {
                        if (project.isDisposed) {
                            onCancelOrFinish()
                            return@invokeLater
                        }
                        val confirm = DirtyRemovalConfirmDialog(project, removedDirs, dirtyCheck)
                        if (confirm.showAndGet()) {
                            executeBackgroundSparseTask(taskTitle, onCancelOrFinish, action)
                        } else {
                            onCancelOrFinish()
                        }
                    }
                } else {
                    executeBackgroundSparseTask(taskTitle, onCancelOrFinish, action)
                }
            }
        }.queue()
    }

    private fun executeBackgroundSparseTask(
        title: String,
        onFinish: () -> Unit = {},
        action: (ProgressIndicator) -> Unit,
    ) {
        object : Task.Backgroundable(project, title, true) {
            override fun run(indicator: ProgressIndicator) {
                indicator.isIndeterminate = true
                try {
                    action(indicator)
                } catch (e: Exception) {
                    projectService.notifyError("Sparse Checkout Failed", e.message ?: "Operation failed.")
                } finally {
                    onFinish()
                }
            }
        }.queue()
    }

    private fun notifyPostApplyResult(
        repoRoot: Path,
        added: Set<String>,
        removed: Set<String>,
        stderr: String,
    ) {
        val lingeringDirs = removed.filter { rel -> Files.exists(repoRoot.resolve(rel)) }
        val summary = buildString {
            if (added.isNotEmpty()) append("Added ${added.size}. ")
            if (removed.isNotEmpty()) append("Removed ${removed.size}. ")
            if (lingeringDirs.isNotEmpty()) {
                append("Kept on disk due to modified/untracked/ignored files: ${lingeringDirs.take(5).joinToString(", ")}")
                if (lingeringDirs.size > 5) append(" (+${lingeringDirs.size - 5} more)")
                append(".")
            }
        }.trim()

        val warningLines = GitOutputParsers.extractWarningLines(stderr)
        if (lingeringDirs.isNotEmpty() || warningLines.isNotEmpty()) {
            if (warningLines.isNotEmpty()) {
                LOG.warn("git sparse-checkout reported warnings: ${warningLines.joinToString(" | ")}")
            }
            val body = buildString {
                if (summary.isNotEmpty()) append(summary)
                if (warningLines.isNotEmpty()) {
                    if (isNotEmpty()) append("\n")
                    append(warningLines.take(3).joinToString("\n"))
                    if (warningLines.size > 3) {
                        append("\n(+${warningLines.size - 3} more warnings — see idea.log)")
                    }
                }
            }.ifEmpty { stderr }
            projectService.notifyWarning(
                "Sparse Checkout Updated with Warnings",
                body,
            )
        } else {
            projectService.notifyInfo(
                "Sparse Checkout Updated",
                summary.ifEmpty { "Sparse-checkout set updated." },
            )
        }
    }

    override fun dispose() {
        // Child disposables registered via Disposer
    }
}
