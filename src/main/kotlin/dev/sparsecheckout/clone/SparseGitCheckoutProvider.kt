package dev.sparsecheckout.clone

import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.ValidationInfo
import com.intellij.openapi.vcs.CheckoutProvider
import com.intellij.openapi.vcs.CheckoutProviderEx
import com.intellij.openapi.vcs.ui.VcsCloneComponent
import com.intellij.openapi.vcs.ui.cloneDialog.VcsCloneDialogComponentStateListener
import javax.swing.JComponent

/**
 * Registers "Git (SparseScope)" directly inside the "Version control" dropdown of the
 * standard "Clone Repository -> Repository URL" view.
 */
class SparseGitCheckoutProvider : CheckoutProviderEx() {

    override fun getVcsName(): String = "Git (SparseScope)"

    override fun getVcsId(): String = "GitSparseScope"

    @Suppress("OVERRIDE_DEPRECATION")
    override fun doCheckout(
        project: Project,
        listener: CheckoutProvider.Listener?,
    ) {
        doCheckout(project, listener, null)
    }

    @Suppress("OVERRIDE_DEPRECATION")
    override fun doCheckout(
        project: Project,
        listener: CheckoutProvider.Listener?,
        predefinedRepositoryUrl: String?,
    ) {
        SparseCloneWorkflow.showStandaloneCloneDialog(
            project = project,
            initialUrl = predefinedRepositoryUrl,
            checkoutListener = listener,
        )
    }

    override fun buildVcsCloneComponent(
        project: Project,
        modalityState: ModalityState,
        dialogStateListener: VcsCloneDialogComponentStateListener,
    ): VcsCloneComponent {
        return SparseVcsCloneComponent(project, dialogStateListener)
    }
}

private class SparseVcsCloneComponent(
    private val project: Project,
    private val dialogStateListener: VcsCloneDialogComponentStateListener,
) : VcsCloneComponent {

    private val formPanel = SparseCloneFormPanel(project) {
        dialogStateListener.onOkActionEnabled(isOkEnabled())
    }

    override fun getView(): JComponent = formPanel

    override fun getPreferredFocusedComponent(): JComponent = formPanel.getPreferredFocusedComponent()

    override fun onComponentSelected(dialogStateListener: VcsCloneDialogComponentStateListener) {
        dialogStateListener.onOkActionNameChanged(getOkButtonText())
        dialogStateListener.onOkActionEnabled(isOkEnabled())
    }

    override fun getOkButtonText(): String = "Clone & Select Folders..."

    override fun isOkEnabled(): Boolean = formPanel.isReadyForClone()

    override fun doValidateAll(): List<ValidationInfo> = formPanel.validateAll()

    override fun doClone(listener: CheckoutProvider.Listener) {
        SparseCloneWorkflow.runTwoStepClone(project, formPanel.buildCloneOptions(), listener)
    }

    override fun dispose() {
        // Nothing to dispose directly
    }
}
