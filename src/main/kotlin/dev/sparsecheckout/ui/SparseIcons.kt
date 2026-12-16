package dev.sparsecheckout.ui

import com.intellij.icons.AllIcons
import com.intellij.openapi.util.IconLoader
import javax.swing.Icon

object SparseIcons {
    @JvmField
    val ToolWindow: Icon = IconLoader.getIcon("/icons/sparseCheckout.svg", SparseIcons::class.java)

    @JvmField
    val FolderIncluded: Icon = AllIcons.Nodes.Folder

    @JvmField
    val FolderExcluded: Icon = IconLoader.getIcon("/icons/sparseFolderExcluded.svg", SparseIcons::class.java)

    @JvmField
    val QuickAdd: Icon = AllIcons.General.Add
}
