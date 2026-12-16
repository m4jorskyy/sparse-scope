package dev.sparsecheckout.ui

import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.DialogWrapper
import com.intellij.ui.JBColor
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBList
import com.intellij.ui.components.JBScrollPane
import com.intellij.util.ui.JBUI
import dev.sparsecheckout.model.DirtyRemovalCheck
import java.awt.BorderLayout
import java.awt.Dimension
import javax.swing.BoxLayout
import javax.swing.JComponent
import javax.swing.JPanel

/**
 * Confirmation dialog shown before excluding directories that contain uncommitted tracked edits
 * (and/or untracked files that Git will intentionally keep on disk).
 */
class DirtyRemovalConfirmDialog(
    project: Project?,
    private val removedDirs: Set<String>,
    private val check: DirtyRemovalCheck,
) : DialogWrapper(project, true) {

    init {
        title = "Uncommitted Changes in Excluded Folders"
        setOKButtonText("Apply Anyway")
        setCancelButtonText("Cancel")
        init()
    }

    override fun createCenterPanel(): JComponent {
        val root = JPanel(BorderLayout(0, JBUI.scale(10)))
        root.preferredSize = Dimension(JBUI.scale(560), JBUI.scale(340))

        val headerPanel = JPanel()
        headerPanel.layout = BoxLayout(headerPanel, BoxLayout.Y_AXIS)

        val dirCount = removedDirs.size
        val summary = buildString {
            append("<html>")
            append("You are about to remove <b>$dirCount</b> ")
            append(if (dirCount == 1) "folder" else "folders")
            append(" from the sparse-checkout set.<br>")
            if (check.hasTrackedChanges) {
                append("Found <b>${check.trackedDirtyFiles.size}</b> uncommitted tracked ")
                append(if (check.trackedDirtyFiles.size == 1) "file" else "files")
                append(". Git will keep modified files on disk and print a warning.<br>")
            }
            if (check.hasUntrackedFiles) {
                append("Found <b>${check.untrackedFiles.size}</b> untracked ")
                append(if (check.untrackedFiles.size == 1) "file" else "files")
                append(". Untracked and ignored files are <b>never deleted</b> by this plugin, so their folders may remain on disk.")
            }
            append("</html>")
        }
        headerPanel.add(JBLabel(summary))
        root.add(headerPanel, BorderLayout.NORTH)

        val displayItems = ArrayList<String>()
        for (entry in check.trackedDirtyFiles.take(100)) {
            displayItems.add("[${entry.statusCode.trim().ifEmpty { "M" }}] ${entry.path}")
        }
        if (check.trackedDirtyFiles.size > 100) {
            displayItems.add("... and ${check.trackedDirtyFiles.size - 100} more modified tracked files")
        }
        for (entry in check.untrackedFiles.take(50)) {
            displayItems.add("[untracked] ${entry.path}")
        }
        if (check.untrackedFiles.size > 50) {
            displayItems.add("... and ${check.untrackedFiles.size - 50} more untracked files")
        }

        val list = JBList(displayItems)
        list.isFocusable = false
        val scrollPane = JBScrollPane(list)
        scrollPane.border = JBUI.Borders.customLine(JBColor.border())
        root.add(scrollPane, BorderLayout.CENTER)

        return root
    }
}
