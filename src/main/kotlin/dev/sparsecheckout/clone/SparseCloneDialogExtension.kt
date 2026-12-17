package dev.sparsecheckout.clone

import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.ValidationInfo
import com.intellij.openapi.vcs.CheckoutProvider
import com.intellij.openapi.vcs.ui.cloneDialog.VcsCloneDialogExtension
import com.intellij.openapi.vcs.ui.cloneDialog.VcsCloneDialogExtensionComponent
import com.intellij.openapi.vcs.ui.cloneDialog.VcsCloneDialogExtensionStatusLine
import dev.sparsecheckout.ui.SparseIcons
import javax.swing.Icon
import javax.swing.JComponent

/**
 * Adds a dedicated "Git Sparse Checkout" provider to the IDE's standard "Get from Version Control" dialog.
 */
class SparseCloneDialogExtension : VcsCloneDialogExtension {

    override fun getName(): String = "SparseScope"

    override fun getIcon(): Icon = SparseIcons.ToolWindow

    override fun getTooltip(): String = "Clone a Git repository using --cone sparse-checkout and select initial folders"

    override fun getAdditionalStatusLines(): List<VcsCloneDialogExtensionStatusLine> {
        return listOf(VcsCloneDialogExtensionStatusLine.greyText("Sparse checkout (--cone)"))
    }

    override fun createMainComponent(
        project: Project,
        modalityState: ModalityState,
    ): VcsCloneDialogExtensionComponent {
        return SparseCloneDialogExtensionComponent(project)
    }
}

private class SparseCloneDialogExtensionComponent(
    private val project: Project,
) : VcsCloneDialogExtensionComponent() {

    private val formPanel = SparseCloneFormPanel(project) {
        updateOkState()
    }

    override fun getView(): JComponent = formPanel

    override fun getPreferredFocusedComponent(): JComponent = formPanel.getPreferredFocusedComponent()

    override fun onComponentSelected() {
        dialogStateListener.onOkActionNameChanged("Clone & Select Folders...")
        updateOkState()
    }

    override fun doValidateAll(): List<ValidationInfo> = formPanel.validateAll()

    override fun doClone(checkoutListener: CheckoutProvider.Listener) {
        val options = formPanel.buildCloneOptions()
        SparseCloneWorkflow.runTwoStepClone(project, options, checkoutListener)
    }

    private fun updateOkState() {
        dialogStateListener.onOkActionEnabled(formPanel.isReadyForClone())
    }
}
