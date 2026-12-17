package dev.sparsecheckout.ui

import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.DialogWrapper
import com.intellij.ui.components.JBLabel
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import dev.sparsecheckout.model.DirectoryTree
import java.awt.BorderLayout
import java.awt.Dimension
import javax.swing.BoxLayout
import javax.swing.JComponent
import javax.swing.JPanel

/**
 * Reusable modal dialog for selecting directories in `--cone` mode.
 * Used in:
 * - Clone Step 2 (picking initial folders before checkout & project open)
 * - Enabling sparse-checkout on a regular Git repository
 * - Converting a legacy non-cone repository to `--cone` mode
 */
class SparseFolderSelectionDialog(
    project: Project?,
    dialogTitle: String,
    private val headerSubtitle: String,
    okButtonText: String,
    private val directoryTree: DirectoryTree,
    initialSelectedRoots: Set<String> = emptySet(),
) : DialogWrapper(project, true) {

    private val selectionCountLabel = JBLabel()
    private lateinit var treePanel: SparseDirectoryTreePanel

    init {
        title = dialogTitle
        setOKButtonText(okButtonText)
        init()
        treePanel.setData(
            tree = directoryTree,
            activeRoots = emptySet(),
            pendingRoots = initialSelectedRoots,
            clearSearch = true,
        )
        updateSelectionSummary(initialSelectedRoots)
    }

    fun getSelectedDirectories(): Set<String> = treePanel.getPendingRoots()

    override fun getPreferredFocusedComponent(): JComponent = treePanel.getPreferredSearchComponent()

    override fun createCenterPanel(): JComponent {
        val root = JPanel(BorderLayout(0, JBUI.scale(8)))
        root.preferredSize = Dimension(JBUI.scale(620), JBUI.scale(480))

        val header = JPanel()
        header.layout = BoxLayout(header, BoxLayout.Y_AXIS)
        header.border = JBUI.Borders.emptyBottom(2)

        val subtitle = JBLabel(headerSubtitle)
        header.add(subtitle)

        val hint = JBLabel(
            "In --cone mode, root-level files are always checked out. Tip: use Shift+Click or Shift+Arrows + Space to select a group of folders."
        )
        hint.foreground = UIUtil.getContextHelpForeground()
        hint.font = JBUI.Fonts.smallFont()
        hint.border = JBUI.Borders.emptyTop(2)
        header.add(hint)

        root.add(header, BorderLayout.NORTH)

        treePanel = SparseDirectoryTreePanel(
            parentDisposable = disposable,
            showStatusFilters = false,
            onQuickAdd = null,
            onSelectionChanged = { diff ->
                updateSelectionSummary(diff.targetConePaths)
            },
        )
        root.add(treePanel, BorderLayout.CENTER)

        selectionCountLabel.foreground = UIUtil.getContextHelpForeground()
        selectionCountLabel.border = JBUI.Borders.emptyTop(4)
        root.add(selectionCountLabel, BorderLayout.SOUTH)

        return root
    }

    private fun updateSelectionSummary(selected: Set<String>) {
        selectionCountLabel.text = when (selected.size) {
            0 -> "Selected: 0 folders (root files only)"
            1 -> "Selected: 1 folder (${selected.first()})"
            else -> "Selected: ${selected.size} cone folder rules"
        }
    }
}
