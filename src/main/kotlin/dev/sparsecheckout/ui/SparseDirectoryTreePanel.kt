package dev.sparsecheckout.ui

import com.intellij.icons.AllIcons
import com.intellij.openapi.Disposable
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.util.SystemInfo
import com.intellij.ui.DocumentAdapter
import com.intellij.ui.JBColor
import com.intellij.ui.SearchTextField
import com.intellij.ui.SimpleColoredComponent
import com.intellij.ui.SimpleTextAttributes
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.treeStructure.Tree
import com.intellij.util.Alarm
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.ThreeStateCheckBox
import com.intellij.util.ui.UIUtil
import dev.sparsecheckout.model.*
import dev.sparsecheckout.search.CompactTreeBuilder
import dev.sparsecheckout.search.CompactTreeResult
import dev.sparsecheckout.search.DisplayTreeNode
import java.awt.*
import java.awt.event.*
import java.util.concurrent.atomic.AtomicLong
import javax.swing.*
import javax.swing.event.DocumentEvent
import javax.swing.tree.DefaultMutableTreeNode
import javax.swing.tree.DefaultTreeModel
import javax.swing.tree.TreeCellRenderer
import javax.swing.tree.TreePath
import javax.swing.tree.TreeSelectionModel

/**
 * Reusable folder-tree panel shared by the Sparse Checkout Tool Window and the
 * initial-folder selection dialogs (Clone Step 2, Enable Sparse Checkout, Convert to Cone).
 *
 * Features:
 * - Ctrl+F (and Cmd+F on macOS) focuses the search field from anywhere inside the panel
 * - Background debounced filtering + Compact Middle Paths + auto-expand safety cap (250)
 * - Tri-state checkboxes implementing `--cone` sibling expansion
 * - Optional 1-click inline "+" quick-add action for excluded folders (when [onQuickAdd] is provided)
 */
class SparseDirectoryTreePanel(
    parentDisposable: Disposable,
    private val showStatusFilters: Boolean = true,
    private val onQuickAdd: ((String) -> Unit)? = null,
    private val onSelectionChanged: ((SelectionDiff) -> Unit)? = null,
) : JPanel(BorderLayout()), Disposable {

    companion object {
        private const val SEARCH_DEBOUNCE_MS = 120
        private const val AUTO_EXPAND_LIMIT = 250
        private const val SYNC_REBUILD_THRESHOLD = 5_000
        private const val CHECKBOX_HIT_WIDTH = 26
        private const val QUICK_ADD_HIT_WIDTH = 30

        private val PENDING_ADD_COLOR = JBColor(Color(0x2E, 0x7D, 0x32), Color(0x6A, 0xAB, 0x73))
        private val PENDING_REMOVE_COLOR = JBColor(Color(0xC6, 0x28, 0x28), Color(0xE0, 0x6C, 0x75))
    }

    private var directoryTree: DirectoryTree = DirectoryTree.EMPTY
    private var activeSelection: ConeSelectionState = ConeSelectionState.EMPTY
    private var pendingSelection: ConeSelectionState = ConeSelectionState.EMPTY
    private var statusFilter: StatusFilter = StatusFilter.ALL
    private var compactMiddlePaths: Boolean = true
    private var hoveredRow: Int = -1
    private var selectionAnchorPath: String? = null
    private var lastCheckboxToggleChecked: Boolean? = null

    private val searchAlarm = Alarm(Alarm.ThreadToUse.POOLED_THREAD, this)
    private val rebuildGeneration = AtomicLong(0L)
    @Volatile
    private var disposed = false

    private val searchField = SearchTextField(false)
    private val statusLabel = JBLabel()
    private val selectMatchesButton = JButton("Select matches")
    private val filterButtons = LinkedHashMap<StatusFilter, JToggleButton>()
    private var lastDirectMatchPaths: Set<String> = emptySet()

    private val rootTreeNode = DefaultMutableTreeNode("ROOT")
    private val treeModel = DefaultTreeModel(rootTreeNode)
    private val tree: Tree = object : Tree(treeModel) {
        override fun processMouseEvent(e: MouseEvent) {
            if (e.id == MouseEvent.MOUSE_PRESSED &&
                SwingUtilities.isLeftMouseButton(e) &&
                !e.isPopupTrigger &&
                handleCheckboxMousePress(e)
            ) {
                return
            }
            super.processMouseEvent(e)
        }
    }

    init {
        com.intellij.openapi.util.Disposer.register(parentDisposable, this)
        setupToolbar()
        setupTree()
        setupShortcuts()
    }

    fun setData(
        tree: DirectoryTree,
        activeRoots: Set<String>,
        pendingRoots: Set<String> = activeRoots,
        clearSearch: Boolean = false,
    ) {
        this.directoryTree = tree
        this.activeSelection = ConeSelectionState.fromRoots(activeRoots)
        this.pendingSelection = ConeSelectionState.fromRoots(pendingRoots)
        if (clearSearch) {
            selectionAnchorPath = null
            lastCheckboxToggleChecked = null
            if (searchField.text.isNotEmpty()) {
                searchField.text = ""
            }
        }
        scheduleRebuild(immediate = true, preserveExpansion = !clearSearch)
        notifyDiffChanged()
    }

    fun resetPendingSelection() {
        pendingSelection = activeSelection
        scheduleRebuild(immediate = true, preserveExpansion = true)
        notifyDiffChanged()
    }

    fun getPendingRoots(): Set<String> = pendingSelection.selectedRoots

    fun getCurrentDiff(): SelectionDiff {
        return ConeSelectionEngine.computeDiff(activeSelection, pendingSelection, directoryTree)
    }

    fun focusSearchField() {
        searchField.requestFocusInWindow()
        searchField.selectText()
    }

    fun getPreferredSearchComponent(): JComponent = searchField.textEditor

    private fun setupToolbar() {
        val topPanel = JPanel()
        topPanel.layout = BoxLayout(topPanel, BoxLayout.Y_AXIS)
        topPanel.border = JBUI.Borders.empty(6, 8, 4, 8)

        val shortcutHint = if (SystemInfo.isMac) "⌘F / Ctrl+F" else "Ctrl+F"
        searchField.textEditor.emptyText.text = "Search folders ($shortcutHint) — multiple: space, comma or ;"
        searchField.maximumSize = Dimension(Int.MAX_VALUE, searchField.preferredSize.height)
        searchField.addDocumentListener(object : DocumentAdapter() {
            override fun textChanged(e: DocumentEvent) {
                scheduleRebuild(immediate = false, preserveExpansion = false)
            }
        })
        searchField.textEditor.addKeyListener(object : KeyAdapter() {
            override fun keyPressed(e: KeyEvent) {
                when (e.keyCode) {
                    KeyEvent.VK_ESCAPE -> {
                        if (searchField.text.isNotEmpty()) {
                            searchField.text = ""
                            e.consume()
                        }
                        tree.requestFocusInWindow()
                    }
                    KeyEvent.VK_DOWN -> {
                        if (tree.rowCount > 0) {
                            tree.setSelectionRow(0)
                            tree.requestFocusInWindow()
                            e.consume()
                        }
                    }
                }
            }
        })
        topPanel.add(searchField)

        val controlsRow = JPanel(BorderLayout(JBUI.scale(6), 0))
        controlsRow.border = JBUI.Borders.emptyTop(4)

        if (showStatusFilters) {
            val filterGroup = ButtonGroup()
            val filterPanel = JPanel(FlowLayout(FlowLayout.LEFT, JBUI.scale(2), 0))
            for (filter in StatusFilter.entries) {
                val btn = JToggleButton(filter.displayName)
                btn.isSelected = (filter == statusFilter)
                btn.isFocusable = false
                btn.putClientProperty("JButton.buttonType", "segmented")
                btn.font = JBUI.Fonts.smallFont()
                btn.margin = JBUI.insets(2, 6, 2, 6)
                btn.addActionListener {
                    if (statusFilter != filter) {
                        statusFilter = filter
                        scheduleRebuild(immediate = true, preserveExpansion = false)
                    }
                }
                filterGroup.add(btn)
                filterButtons[filter] = btn
                filterPanel.add(btn)
            }
            controlsRow.add(filterPanel, BorderLayout.WEST)
        }

        val rightControls = JPanel(FlowLayout(FlowLayout.RIGHT, JBUI.scale(6), 0))
        selectMatchesButton.isFocusable = false
        selectMatchesButton.font = JBUI.Fonts.smallFont()
        selectMatchesButton.margin = JBUI.insets(1, 6, 1, 6)
        selectMatchesButton.isVisible = false
        selectMatchesButton.toolTipText = "Check all folders matching the current search query"
        selectMatchesButton.addActionListener { selectCurrentMatches() }
        rightControls.add(selectMatchesButton)

        statusLabel.foreground = UIUtil.getContextHelpForeground()
        statusLabel.font = JBUI.Fonts.smallFont()
        statusLabel.horizontalAlignment = SwingConstants.RIGHT
        rightControls.add(statusLabel)
        controlsRow.add(rightControls, BorderLayout.EAST)

        topPanel.add(controlsRow)
        add(topPanel, BorderLayout.NORTH)
    }

    private fun setupTree() {
        tree.isRootVisible = false
        tree.showsRootHandles = true
        tree.selectionModel.selectionMode = TreeSelectionModel.DISCONTIGUOUS_TREE_SELECTION
        tree.rowHeight = JBUI.scale(24)
        tree.emptyText.text = "No folders to display"
        tree.cellRenderer = SparseTreeCellRenderer()
        ToolTipManager.sharedInstance().registerComponent(tree)

        tree.addMouseMotionListener(object : MouseMotionAdapter() {
            override fun mouseMoved(e: MouseEvent) {
                val row = tree.getRowForLocation(e.x, e.y)
                if (row != hoveredRow) {
                    val prev = hoveredRow
                    hoveredRow = row
                    if (prev >= 0) tree.getRowBounds(prev)?.let { tree.repaint(it) }
                    if (row >= 0) tree.getRowBounds(row)?.let { tree.repaint(it) }
                }
            }
        })

        tree.addMouseListener(object : MouseAdapter() {
            override fun mouseExited(e: MouseEvent) {
                if (hoveredRow >= 0) {
                    val prev = hoveredRow
                    hoveredRow = -1
                    tree.getRowBounds(prev)?.let { tree.repaint(it) }
                }
            }

            override fun mousePressed(e: MouseEvent) {
                if (e.isPopupTrigger) {
                    showContextMenu(e)
                    return
                }
                if (!SwingUtilities.isLeftMouseButton(e)) return

                val path = tree.getPathForLocation(e.x, e.y) ?: return
                val bounds = tree.getPathBounds(path) ?: return
                val node = displayNodeAtPath(path) ?: return

                // Inline quick-add "+" button on right edge of visible viewport row
                if (onQuickAdd != null && node.activeCheckState != CheckState.CHECKED) {
                    val quickAddWidth = JBUI.scale(QUICK_ADD_HIT_WIDTH)
                    val visibleRight = tree.visibleRect.x + tree.visibleRect.width
                    val rowRight = maxOf(bounds.x + bounds.width, visibleRight)
                    if (e.x >= rowRight - quickAddWidth && e.x <= rowRight) {
                        onQuickAdd.invoke(node.fullPath)
                        e.consume()
                        return
                    }
                }

                // Track plain row clicks as anchor so a subsequent Shift+Click on another checkbox works cleanly.
                if (!e.isShiftDown && !e.isControlDown && !e.isMetaDown) {
                    selectionAnchorPath = node.fullPath
                    lastCheckboxToggleChecked = null
                }
            }

            override fun mouseReleased(e: MouseEvent) {
                if (e.isPopupTrigger) {
                    showContextMenu(e)
                }
            }
        })

        tree.addKeyListener(object : KeyAdapter() {
            override fun keyPressed(e: KeyEvent) {
                val selectedNodes = selectedDisplayNodes()
                if (selectedNodes.isEmpty()) return
                when {
                    e.keyCode == KeyEvent.VK_SPACE -> {
                        if (selectedNodes.size > 1) {
                            val shouldCheck = selectedNodes.any { it.pendingCheckState != CheckState.CHECKED }
                            applyGroupToggle(selectedNodes.map { it.fullPath }, shouldCheck)
                        } else {
                            togglePath(selectedNodes.first().fullPath)
                        }
                        e.consume()
                    }
                    e.keyCode == KeyEvent.VK_ENTER &&
                        (e.isControlDown || e.isMetaDown || e.isAltDown) &&
                        onQuickAdd != null -> {
                        val node = selectedNodes.first()
                        if (node.activeCheckState != CheckState.CHECKED) {
                            onQuickAdd.invoke(node.fullPath)
                            e.consume()
                        }
                    }
                }
            }
        })

        val scrollPane = JBScrollPane(tree)
        scrollPane.border = JBUI.Borders.customLine(JBColor.border(), 1, 0, 0, 0)
        add(scrollPane, BorderLayout.CENTER)
    }

    private fun setupShortcuts() {
        val actionKey = "sparseCheckout.focusSearch"
        val focusAction = object : AbstractAction() {
            override fun actionPerformed(e: ActionEvent) {
                focusSearchField()
            }
        }

        val ctrlF = KeyStroke.getKeyStroke(KeyEvent.VK_F, InputEvent.CTRL_DOWN_MASK)
        val menuF = KeyStroke.getKeyStroke(KeyEvent.VK_F, Toolkit.getDefaultToolkit().menuShortcutKeyMaskEx)

        val panelInputMap = getInputMap(WHEN_ANCESTOR_OF_FOCUSED_COMPONENT)
        panelInputMap.put(ctrlF, actionKey)
        panelInputMap.put(menuF, actionKey)
        actionMap.put(actionKey, focusAction)

        val treeInputMap = tree.getInputMap(WHEN_FOCUSED)
        treeInputMap.put(ctrlF, actionKey)
        treeInputMap.put(menuF, actionKey)
        tree.actionMap.put(actionKey, focusAction)
    }

    private fun showContextMenu(e: MouseEvent) {
        val path = tree.getPathForLocation(e.x, e.y) ?: return
        val node = displayNodeAtPath(path) ?: return
        if (!tree.isPathSelected(path)) {
            tree.selectionPath = path
            selectionAnchorPath = node.fullPath
            lastCheckboxToggleChecked = null
        }

        val selectedNodes = selectedDisplayNodes()
        val popup = JPopupMenu()
        if (selectedNodes.size > 1) {
            val selectedPaths = selectedNodes.map { it.fullPath }
            if (selectedNodes.any { it.pendingCheckState != CheckState.CHECKED }) {
                val includeAll = JMenuItem("Mark ${selectedNodes.size} Selected Folders for Inclusion")
                includeAll.addActionListener { applyGroupToggle(selectedPaths, check = true) }
                popup.add(includeAll)
            }
            if (selectedNodes.any { it.pendingCheckState != CheckState.UNCHECKED }) {
                val excludeAll = JMenuItem("Mark ${selectedNodes.size} Selected Folders for Exclusion")
                excludeAll.addActionListener { applyGroupToggle(selectedPaths, check = false) }
                popup.add(excludeAll)
            }
            if (popup.componentCount > 0) {
                popup.show(tree, e.x, e.y)
            }
            return
        }

        if (onQuickAdd != null && node.activeCheckState != CheckState.CHECKED) {
            val addNowItem = JMenuItem("Add '${node.fullPath}' Now", SparseIcons.QuickAdd)
            addNowItem.addActionListener { onQuickAdd.invoke(node.fullPath) }
            popup.add(addNowItem)
            popup.addSeparator()
        }

        when (node.pendingCheckState) {
            CheckState.CHECKED -> {
                val excludeItem = JMenuItem("Mark for Exclusion")
                excludeItem.addActionListener {
                    selectionAnchorPath = node.fullPath
                    lastCheckboxToggleChecked = false
                    pendingSelection = ConeSelectionEngine.deselect(node.fullPath, pendingSelection, directoryTree)
                    scheduleRebuild(immediate = true, preserveExpansion = true)
                    notifyDiffChanged()
                }
                popup.add(excludeItem)
            }
            CheckState.INDETERMINATE -> {
                val includeAllItem = JMenuItem("Include Entire Folder")
                includeAllItem.addActionListener {
                    selectionAnchorPath = node.fullPath
                    lastCheckboxToggleChecked = true
                    pendingSelection = ConeSelectionEngine.select(node.fullPath, pendingSelection)
                    scheduleRebuild(immediate = true, preserveExpansion = true)
                    notifyDiffChanged()
                }
                popup.add(includeAllItem)

                val excludeAllItem = JMenuItem("Exclude Entire Subtree")
                excludeAllItem.addActionListener {
                    selectionAnchorPath = node.fullPath
                    lastCheckboxToggleChecked = false
                    pendingSelection = ConeSelectionEngine.deselect(node.fullPath, pendingSelection, directoryTree)
                    scheduleRebuild(immediate = true, preserveExpansion = true)
                    notifyDiffChanged()
                }
                popup.add(excludeAllItem)
            }
            CheckState.UNCHECKED -> {
                val includeItem = JMenuItem("Mark for Inclusion")
                includeItem.addActionListener {
                    selectionAnchorPath = node.fullPath
                    lastCheckboxToggleChecked = true
                    pendingSelection = ConeSelectionEngine.select(node.fullPath, pendingSelection)
                    scheduleRebuild(immediate = true, preserveExpansion = true)
                    notifyDiffChanged()
                }
                popup.add(includeItem)
            }
        }

        popup.show(tree, e.x, e.y)
    }

    /**
     * Intercepts checkbox clicks before BasicTreeUI runs so clicking a checkbox inside an existing
     * Shift/Cmd multi-selection toggles the whole selected group instead of collapsing selection first.
     */
    private fun handleCheckboxMousePress(e: MouseEvent): Boolean {
        val path = tree.getPathForLocation(e.x, e.y) ?: return false
        val bounds = tree.getPathBounds(path) ?: return false
        val node = displayNodeAtPath(path) ?: return false

        val relX = e.x - bounds.x
        val checkHitWidth = JBUI.scale(CHECKBOX_HIT_WIDTH)
        if (relX !in 0..checkHitWidth) return false

        tree.requestFocusInWindow()
        val selectedNodes = selectedDisplayNodes()
        when {
            e.isShiftDown -> toggleShiftRange(node)
            selectedNodes.size > 1 && tree.isPathSelected(path) -> {
                val shouldCheck = node.pendingCheckState != CheckState.CHECKED
                applyGroupToggle(selectedNodes.map { it.fullPath }, shouldCheck)
            }
            else -> togglePath(node.fullPath, selectOnlyToggled = true)
        }
        e.consume()
        return true
    }

    private fun togglePath(path: String, selectOnlyToggled: Boolean = false) {
        pendingSelection = ConeSelectionEngine.toggle(path, pendingSelection, directoryTree)
        selectionAnchorPath = path
        lastCheckboxToggleChecked = (pendingSelection.checkStateOf(path) == CheckState.CHECKED)
        if (selectOnlyToggled) {
            scheduleRebuild(
                immediate = true,
                preserveExpansion = true,
                overrideSelectedPaths = setOf(path),
                overrideAnchorPath = path,
                overrideLeadPath = path,
            )
        } else {
            scheduleRebuild(immediate = true, preserveExpansion = true)
        }
        notifyDiffChanged()
    }

    private fun toggleShiftRange(targetNode: DisplayTreeNode) {
        val visiblePaths = collectVisibleRowPaths()
        val anchor = selectionAnchorPath ?: displayNodeAtPath(tree.anchorSelectionPath)?.fullPath
        val rangePaths = ConeSelectionEngine.resolveVisibleRange(visiblePaths, anchor, targetNode.fullPath)
        if (rangePaths.isEmpty()) {
            togglePath(targetNode.fullPath)
            return
        }

        val shouldCheck = lastCheckboxToggleChecked ?: (targetNode.pendingCheckState != CheckState.CHECKED)
        if (selectionAnchorPath == null) {
            selectionAnchorPath = anchor ?: targetNode.fullPath
        }
        lastCheckboxToggleChecked = shouldCheck
        pendingSelection = ConeSelectionEngine.applyGroupSelection(
            paths = rangePaths,
            check = shouldCheck,
            current = pendingSelection,
            tree = directoryTree,
        )
        scheduleRebuild(
            immediate = true,
            preserveExpansion = true,
            overrideSelectedPaths = rangePaths.toSet(),
            overrideAnchorPath = selectionAnchorPath,
            overrideLeadPath = targetNode.fullPath,
        )
        notifyDiffChanged()
    }

    private fun applyGroupToggle(paths: Collection<String>, check: Boolean) {
        if (paths.isEmpty()) return
        lastCheckboxToggleChecked = check
        pendingSelection = ConeSelectionEngine.applyGroupSelection(
            paths = paths,
            check = check,
            current = pendingSelection,
            tree = directoryTree,
        )
        scheduleRebuild(immediate = true, preserveExpansion = true)
        notifyDiffChanged()
    }

    private fun selectCurrentMatches() {
        val matches = lastDirectMatchPaths
        if (matches.isEmpty()) return
        val next = ConeSelectionEngine.selectAll(matches, pendingSelection)
        if (next.selectedRoots != pendingSelection.selectedRoots) {
            pendingSelection = next
            scheduleRebuild(immediate = true, preserveExpansion = true)
            notifyDiffChanged()
        }
    }

    private fun displayNodeAtPath(treePath: TreePath?): DisplayTreeNode? {
        val node = treePath?.lastPathComponent as? DefaultMutableTreeNode ?: return null
        return node.userObject as? DisplayTreeNode
    }

    private fun selectedDisplayNodes(): List<DisplayTreeNode> {
        return tree.selectionPaths.orEmpty().mapNotNull(::displayNodeAtPath)
    }

    private fun collectVisibleRowPaths(): List<String> {
        val count = tree.rowCount
        if (count <= 0) return emptyList()
        val result = ArrayList<String>(count)
        for (row in 0 until count) {
            displayNodeAtPath(tree.getPathForRow(row))?.fullPath?.let { result.add(it) }
        }
        return result
    }

    private fun notifyDiffChanged() {
        onSelectionChanged?.invoke(getCurrentDiff())
    }

    private fun scheduleRebuild(
        immediate: Boolean,
        preserveExpansion: Boolean,
        overrideSelectedPaths: Set<String>? = null,
        overrideAnchorPath: String? = null,
        overrideLeadPath: String? = null,
    ) {
        if (disposed) return
        val generation = rebuildGeneration.incrementAndGet()
        val snapshotTree = directoryTree
        val snapshotActive = activeSelection
        val snapshotPending = pendingSelection
        val snapshotFilter = statusFilter
        val snapshotQuery = searchField.text
        val snapshotCompact = compactMiddlePaths

        searchAlarm.cancelAllRequests()

        // Fast-path synchronous render on EDT for small/medium trees so modal dialogs open already populated.
        if (immediate && SwingUtilities.isEventDispatchThread() && snapshotTree.size <= SYNC_REBUILD_THRESHOLD) {
            val result = CompactTreeBuilder.build(
                tree = snapshotTree,
                activeSelection = snapshotActive,
                pendingSelection = snapshotPending,
                statusFilter = snapshotFilter,
                searchQuery = snapshotQuery,
                compactMiddlePaths = snapshotCompact,
            )
            applyTreeResult(
                result = result,
                query = snapshotQuery,
                preserveExpansion = preserveExpansion,
                overrideSelectedPaths = overrideSelectedPaths,
                overrideAnchorPath = overrideAnchorPath,
                overrideLeadPath = overrideLeadPath,
            )
            return
        }

        if (immediate && snapshotTree.size > SYNC_REBUILD_THRESHOLD && rootTreeNode.childCount == 0) {
            tree.emptyText.text = "Loading ${snapshotTree.size} folders..."
        }

        val delay = if (immediate) 0 else SEARCH_DEBOUNCE_MS
        searchAlarm.addRequest(
            {
                if (disposed || rebuildGeneration.get() != generation) return@addRequest
                val result = CompactTreeBuilder.build(
                    tree = snapshotTree,
                    activeSelection = snapshotActive,
                    pendingSelection = snapshotPending,
                    statusFilter = snapshotFilter,
                    searchQuery = snapshotQuery,
                    compactMiddlePaths = snapshotCompact,
                )
                // Build Swing node wrappers off EDT so large monorepo trees don't stall the UI thread.
                val prebuiltRoots = result.roots.map { toSwingNode(it) }
                // Use ModalityState.any() so updates execute inside modal DialogWrappers (e.g. Clone Step 2).
                ApplicationManager.getApplication().invokeLater(
                    {
                        if (disposed || rebuildGeneration.get() != generation) return@invokeLater
                        applyTreeResult(
                            result = result,
                            query = snapshotQuery,
                            preserveExpansion = preserveExpansion,
                            prebuiltRoots = prebuiltRoots,
                            overrideSelectedPaths = overrideSelectedPaths,
                            overrideAnchorPath = overrideAnchorPath,
                            overrideLeadPath = overrideLeadPath,
                        )
                    },
                    ModalityState.any(),
                )
            },
            delay,
        )
    }

    private fun applyTreeResult(
        result: CompactTreeResult,
        query: String,
        preserveExpansion: Boolean,
        prebuiltRoots: List<DefaultMutableTreeNode>? = null,
        overrideSelectedPaths: Set<String>? = null,
        overrideAnchorPath: String? = null,
        overrideLeadPath: String? = null,
    ) {
        val previouslyExpanded = if (preserveExpansion) collectExpandedPaths() else emptySet()
        val targetSelectedPaths = overrideSelectedPaths
            ?: selectedDisplayNodes().mapTo(LinkedHashSet()) { it.fullPath }
        val targetAnchorPath = overrideAnchorPath
            ?: displayNodeAtPath(tree.anchorSelectionPath)?.fullPath
            ?: selectionAnchorPath
        val targetLeadPath = overrideLeadPath
            ?: displayNodeAtPath(tree.leadSelectionPath)?.fullPath

        rootTreeNode.removeAllChildren()
        if (prebuiltRoots != null) {
            for (swingRoot in prebuiltRoots) {
                rootTreeNode.add(swingRoot)
            }
        } else {
            for (root in result.roots) {
                rootTreeNode.add(toSwingNode(root))
            }
        }
        treeModel.reload()

        if (query.isBlank() && result.roots.isEmpty()) {
            tree.emptyText.text = when (statusFilter) {
                StatusFilter.CHECKED_OUT -> "No checked-out folders (root files only)"
                StatusFilter.EXCLUDED -> "All folders are currently checked out"
                StatusFilter.ALL -> "No folders in repository"
            }
        } else if (result.roots.isEmpty()) {
            tree.emptyText.text = "No folders matching \"$query\""
        }

        val expandedCount = if (query.isNotBlank()) {
            expandUpToLimit(TreePath(rootTreeNode), AUTO_EXPAND_LIMIT)
        } else if (preserveExpansion && previouslyExpanded.isNotEmpty()) {
            restoreExpandedPaths(TreePath(rootTreeNode), previouslyExpanded)
            0
        } else {
            // Expand single top-level root for convenience when browsing unfiltered.
            if (rootTreeNode.childCount == 1) {
                val firstChild = rootTreeNode.getChildAt(0)
                tree.expandPath(TreePath(arrayOf(rootTreeNode, firstChild)))
            }
            0
        }

        restoreSelection(targetSelectedPaths, targetAnchorPath, targetLeadPath)

        lastDirectMatchPaths = if (query.isNotBlank()) result.directMatchPaths else emptySet()
        selectMatchesButton.isVisible = query.isNotBlank() &&
            lastDirectMatchPaths.isNotEmpty() &&
            lastDirectMatchPaths.size <= AUTO_EXPAND_LIMIT
        if (selectMatchesButton.isVisible) {
            val minimalCount = ConeSelectionEngine.normalize(lastDirectMatchPaths).size
            selectMatchesButton.text = "Select $minimalCount ${if (minimalCount == 1) "match" else "matches"}"
        }

        statusLabel.text = when {
            query.isNotBlank() && result.totalDirectMatches > AUTO_EXPAND_LIMIT ->
                "${result.totalDirectMatches} matches (first $AUTO_EXPAND_LIMIT expanded)"
            query.isNotBlank() ->
                "${result.totalDirectMatches} ${if (result.totalDirectMatches == 1) "match" else "matches"}"
            else ->
                "${directoryTree.size} ${if (directoryTree.size == 1) "folder" else "folders"}"
        }
        // Avoid unused warning while keeping expand count available for future metrics.
        if (expandedCount < 0) statusLabel.text = ""
    }

    private fun toSwingNode(display: DisplayTreeNode): DefaultMutableTreeNode {
        val swingNode = DefaultMutableTreeNode(display)
        for (child in display.children) {
            swingNode.add(toSwingNode(child))
        }
        return swingNode
    }

    private fun collectExpandedPaths(): Set<String> {
        val result = HashSet<String>()
        val enumPaths = tree.getExpandedDescendants(TreePath(rootTreeNode)) ?: return result
        while (enumPaths.hasMoreElements()) {
            val tp = enumPaths.nextElement()
            val obj = (tp.lastPathComponent as? DefaultMutableTreeNode)?.userObject as? DisplayTreeNode
            if (obj != null) result.add(obj.fullPath)
        }
        return result
    }

    private fun restoreExpandedPaths(parentPath: TreePath, expandedSet: Set<String>) {
        val node = parentPath.lastPathComponent as DefaultMutableTreeNode
        for (i in 0 until node.childCount) {
            val child = node.getChildAt(i) as DefaultMutableTreeNode
            val childPath = parentPath.pathByAddingChild(child)
            val display = child.userObject as? DisplayTreeNode
            if (display != null && display.fullPath in expandedSet) {
                tree.expandPath(childPath)
                restoreExpandedPaths(childPath, expandedSet)
            }
        }
    }

    private fun expandUpToLimit(rootPath: TreePath, limit: Int): Int {
        var expanded = 0
        val queue = ArrayDeque<TreePath>()
        queue.add(rootPath)
        while (queue.isNotEmpty() && expanded < limit) {
            val current = queue.removeFirst()
            val node = current.lastPathComponent as DefaultMutableTreeNode
            for (i in 0 until node.childCount) {
                if (expanded >= limit) break
                val child = node.getChildAt(i) as DefaultMutableTreeNode
                val childPath = current.pathByAddingChild(child)
                if (!child.isLeaf) {
                    tree.expandPath(childPath)
                    expanded++
                    queue.add(childPath)
                }
            }
        }
        return expanded
    }

    private fun restoreSelection(
        targetSelectedPaths: Set<String>,
        targetAnchorPath: String?,
        targetLeadPath: String?,
    ) {
        if (targetSelectedPaths.isEmpty() && targetAnchorPath == null && targetLeadPath == null) return
        val wanted = HashSet<String>(targetSelectedPaths)
        if (targetAnchorPath != null) wanted.add(targetAnchorPath)
        if (targetLeadPath != null) wanted.add(targetLeadPath)

        val found = HashMap<String, TreePath>()
        collectTreePathsByFullPath(TreePath(rootTreeNode), wanted, found)

        if (targetSelectedPaths.isNotEmpty()) {
            val restored = targetSelectedPaths.mapNotNull { found[it] }
            if (restored.isNotEmpty()) {
                tree.selectionPaths = restored.toTypedArray()
            }
        }
        targetAnchorPath?.let { found[it] }?.let { tree.anchorSelectionPath = it }
        targetLeadPath?.let { found[it] }?.let { tree.leadSelectionPath = it }
    }

    private fun collectTreePathsByFullPath(
        parentPath: TreePath,
        wanted: Set<String>,
        out: MutableMap<String, TreePath>,
    ) {
        if (out.size >= wanted.size) return
        val node = parentPath.lastPathComponent as DefaultMutableTreeNode
        for (i in 0 until node.childCount) {
            val child = node.getChildAt(i) as DefaultMutableTreeNode
            val childPath = parentPath.pathByAddingChild(child)
            val display = child.userObject as? DisplayTreeNode
            if (display != null && display.fullPath in wanted) {
                out[display.fullPath] = childPath
                if (out.size >= wanted.size) return
            }
            if (tree.isExpanded(childPath)) {
                collectTreePathsByFullPath(childPath, wanted, out)
                if (out.size >= wanted.size) return
            }
        }
    }

    override fun dispose() {
        disposed = true
        searchAlarm.cancelAllRequests()
    }

    private inner class SparseTreeCellRenderer : JPanel(BorderLayout(JBUI.scale(4), 0)), TreeCellRenderer {
        private val checkBox = ThreeStateCheckBox()
        private val textComponent = SimpleColoredComponent()
        private val quickAddLabel = JBLabel(SparseIcons.QuickAdd)

        init {
            isOpaque = false
            checkBox.isOpaque = false
            checkBox.border = JBUI.Borders.empty(0, 2, 0, 0)
            textComponent.isOpaque = false
            textComponent.ipad = JBUI.emptyInsets()
            quickAddLabel.border = JBUI.Borders.empty(0, 6, 0, 4)

            add(checkBox, BorderLayout.WEST)
            add(textComponent, BorderLayout.CENTER)
            add(quickAddLabel, BorderLayout.EAST)
        }

        override fun getTreeCellRendererComponent(
            tree: JTree,
            value: Any?,
            selected: Boolean,
            expanded: Boolean,
            leaf: Boolean,
            row: Int,
            hasFocus: Boolean,
        ): Component {
            val display = (value as? DefaultMutableTreeNode)?.userObject as? DisplayTreeNode
            textComponent.clear()
            if (display == null) {
                checkBox.isVisible = false
                quickAddLabel.isVisible = false
                return this
            }

            checkBox.isVisible = true
            checkBox.state = when (display.pendingCheckState) {
                CheckState.CHECKED -> ThreeStateCheckBox.State.SELECTED
                CheckState.INDETERMINATE -> ThreeStateCheckBox.State.DONT_CARE
                CheckState.UNCHECKED -> ThreeStateCheckBox.State.NOT_SELECTED
            }

            textComponent.icon = when (display.activeCheckState) {
                CheckState.CHECKED -> SparseIcons.FolderIncluded
                CheckState.INDETERMINATE -> AllIcons.Nodes.Folder
                CheckState.UNCHECKED -> SparseIcons.FolderExcluded
            }

            val baseAttr = when {
                selected -> SimpleTextAttributes.REGULAR_ATTRIBUTES
                display.activeCheckState == CheckState.UNCHECKED -> SimpleTextAttributes.GRAYED_ATTRIBUTES
                else -> SimpleTextAttributes.REGULAR_ATTRIBUTES
            }

            appendHighlightedLabel(display.displayLabel, display.highlightRangesInLabel, baseAttr)

            if (display.isPendingChange) {
                when {
                    display.pendingCheckState == CheckState.CHECKED && display.activeCheckState != CheckState.CHECKED -> {
                        textComponent.append(
                            "  +add",
                            SimpleTextAttributes(SimpleTextAttributes.STYLE_BOLD, PENDING_ADD_COLOR),
                        )
                    }
                    display.pendingCheckState == CheckState.UNCHECKED && display.activeCheckState != CheckState.UNCHECKED -> {
                        textComponent.append(
                            "  -remove",
                            SimpleTextAttributes(SimpleTextAttributes.STYLE_BOLD, PENDING_REMOVE_COLOR),
                        )
                    }
                    display.pendingCheckState == CheckState.INDETERMINATE -> {
                        textComponent.append("  (partial)", SimpleTextAttributes.GRAYED_ITALIC_ATTRIBUTES)
                    }
                }
            } else if (display.activeCheckState == CheckState.UNCHECKED) {
                textComponent.append("  (excluded)", SimpleTextAttributes.GRAYED_SMALL_ATTRIBUTES)
            }

            val showQuickAdd = onQuickAdd != null &&
                display.activeCheckState != CheckState.CHECKED &&
                (selected || row == hoveredRow)
            quickAddLabel.isVisible = showQuickAdd
            quickAddLabel.toolTipText = "Add '${display.fullPath}' immediately"

            toolTipText = buildString {
                append(display.fullPath)
                append(" — ")
                append(
                    when (display.activeCheckState) {
                        CheckState.CHECKED -> "checked out"
                        CheckState.INDETERMINATE -> "partially checked out"
                        CheckState.UNCHECKED -> "not in sparse-checkout set"
                    }
                )
            }

            return this
        }

        private fun appendHighlightedLabel(
            label: String,
            ranges: List<IntRange>,
            baseAttr: SimpleTextAttributes,
        ) {
            if (ranges.isEmpty()) {
                textComponent.append(label, baseAttr)
                return
            }

            val matchAttr = SimpleTextAttributes(
                baseAttr.style or SimpleTextAttributes.STYLE_SEARCH_MATCH,
                baseAttr.fgColor,
            )
            var cursor = 0
            for (range in ranges) {
                val start = range.first.coerceIn(0, label.length)
                val endExclusive = (range.last + 1).coerceIn(start, label.length)
                if (start > cursor) {
                    textComponent.append(label.substring(cursor, start), baseAttr)
                }
                if (endExclusive > start) {
                    textComponent.append(label.substring(start, endExclusive), matchAttr)
                }
                cursor = endExclusive
            }
            if (cursor < label.length) {
                textComponent.append(label.substring(cursor), baseAttr)
            }
        }
    }
}
