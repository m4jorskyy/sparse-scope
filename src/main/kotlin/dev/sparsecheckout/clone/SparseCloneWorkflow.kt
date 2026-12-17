package dev.sparsecheckout.clone

import com.intellij.notification.NotificationGroupManager
import com.intellij.notification.NotificationType
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.progress.ProgressIndicator
import com.intellij.openapi.progress.Task
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.DialogWrapper
import com.intellij.openapi.ui.ValidationInfo
import com.intellij.openapi.vcs.CheckoutProvider
import com.intellij.openapi.vcs.checkout.CompositeCheckoutListener
import com.intellij.openapi.vfs.VfsUtil
import com.intellij.openapi.vfs.VirtualFileManager
import com.intellij.util.ui.JBUI
import dev.sparsecheckout.git.GitSparseCheckoutService
import dev.sparsecheckout.git.SparseCheckoutProjectService
import dev.sparsecheckout.model.SparseCloneOptions
import dev.sparsecheckout.ui.SparseFolderSelectionDialog
import git4idea.GitVcs
import java.awt.Dimension
import javax.swing.JComponent

/**
 * Orchestrates the 2-step Sparse Checkout clone workflow:
 * 1) Background metadata clone (`git clone --no-checkout --sparse [--filter=...]`)
 * 2) Modal folder selection dialog (reusing [SparseFolderSelectionDialog] with Ctrl+F)
 * 3) Finalize `sparse-checkout init --cone`, `set`, `checkout`, and open project via [CheckoutProvider.Listener]
 *    (or clean up the cloned target directory on Cancel).
 */
object SparseCloneWorkflow {

    fun showStandaloneCloneDialog(
        project: Project,
        initialUrl: String? = null,
        checkoutListener: CheckoutProvider.Listener? = null,
    ) {
        val dialog = StandaloneSparseCloneDialog(project, initialUrl)
        if (!dialog.showAndGet()) return
        val options = dialog.getCloneOptions()
        runTwoStepClone(
            project = project,
            options = options,
            checkoutListener = checkoutListener ?: CompositeCheckoutListener(project),
        )
    }

    fun runTwoStepClone(
        project: Project,
        options: SparseCloneOptions,
        checkoutListener: CheckoutProvider.Listener,
    ) {
        val gitService = GitSparseCheckoutService.getInstance()

        object : Task.Backgroundable(project, "Cloning '${options.directoryName}' (Sparse Metadata)", true) {
            override fun run(indicator: ProgressIndicator) {
                indicator.isIndeterminate = true
                indicator.text = "Fetching repository structure from ${options.repositoryUrl}..."

                val metadataResult = try {
                    gitService.cloneMetadata(project, options) { progressLine ->
                        indicator.text2 = progressLine
                    }
                } catch (e: Exception) {
                    notify(
                        project = project,
                        title = "Sparse Clone Failed",
                        content = e.message ?: "Failed to clone repository metadata.",
                        type = NotificationType.ERROR,
                    )
                    return
                }

                if (indicator.isCanceled) {
                    gitService.deleteDirectoryQuietly(metadataResult.targetDirectory)
                    return
                }

                if (metadataResult.fellBackFromFilter) {
                    notify(
                        project = project,
                        title = "Partial Clone Not Supported by Remote",
                        content = "Remote server does not support --filter=${options.filter.cliValue}. Continued with standard sparse clone.",
                        type = NotificationType.WARNING,
                    )
                }

                ApplicationManager.getApplication().invokeLater {
                    if (project.isDisposed) {
                        ApplicationManager.getApplication().executeOnPooledThread {
                            gitService.deleteDirectoryQuietly(metadataResult.targetDirectory)
                        }
                        return@invokeLater
                    }

                    val folderDialog = SparseFolderSelectionDialog(
                        project = project,
                        dialogTitle = "Select Initial Folders — ${options.directoryName}",
                        headerSubtitle = "Choose the folders to check out for '${options.directoryName}' (${metadataResult.directoryTree.size} folders found).",
                        okButtonText = "Checkout & Open Project",
                        directoryTree = metadataResult.directoryTree,
                        initialSelectedRoots = emptySet(),
                    )

                    if (!folderDialog.showAndGet()) {
                        ApplicationManager.getApplication().executeOnPooledThread {
                            gitService.deleteDirectoryQuietly(metadataResult.targetDirectory)
                        }
                        return@invokeLater
                    }

                    val selectedDirs = folderDialog.getSelectedDirectories()
                    finalizeAndOpen(
                        project = project,
                        options = options,
                        selectedDirs = selectedDirs,
                        checkoutListener = checkoutListener,
                    )
                }
            }
        }.queue()
    }

    private fun finalizeAndOpen(
        project: Project,
        options: SparseCloneOptions,
        selectedDirs: Set<String>,
        checkoutListener: CheckoutProvider.Listener,
    ) {
        val gitService = GitSparseCheckoutService.getInstance()
        val targetDir = options.targetDirectory

        object : Task.Backgroundable(project, "Checking Out Sparse Folders for '${options.directoryName}'", true) {
            override fun run(indicator: ProgressIndicator) {
                indicator.isIndeterminate = true
                indicator.text = "Configuring sparse-checkout (--cone) and materializing files..."
                try {
                    gitService.finalizeSparseClone(
                        project = project,
                        repoRoot = targetDir,
                        selectedDirs = selectedDirs,
                        remoteUrl = options.repositoryUrl,
                    ) { line ->
                        indicator.text2 = line
                    }
                } catch (e: Exception) {
                    notify(
                        project = project,
                        title = "Sparse Checkout Failed",
                        content = e.message ?: "Failed to finalize sparse checkout.",
                        type = NotificationType.ERROR,
                    )
                    return
                }

                val vf = VirtualFileManager.getInstance().refreshAndFindFileByNioPath(targetDir)
                if (vf != null) {
                    VfsUtil.markDirtyAndRefresh(false, true, true, vf)
                }

                // CheckoutListeners (ProjectDirCheckoutListener / PlatformProjectCheckoutListener)
                // require a non-EDT thread and will display the native "Open Project" dialog.
                indicator.text = "Opening project..."
                checkoutListener.directoryCheckedOut(targetDir.toFile(), GitVcs.getKey())
                checkoutListener.checkoutCompleted()
            }
        }.queue()
    }

    private fun notify(project: Project, title: String, content: String, type: NotificationType) {
        NotificationGroupManager.getInstance()
            .getNotificationGroup(SparseCheckoutProjectService.NOTIFICATION_GROUP_ID)
            .createNotification(title, content, type)
            .notify(project)
    }
}

private class StandaloneSparseCloneDialog(
    project: Project,
    initialUrl: String? = null,
) : DialogWrapper(project, true) {

    private val formPanel = SparseCloneFormPanel(project, initialUrl = initialUrl)

    init {
        title = "Clone with Sparse Checkout"
        setOKButtonText("Clone & Select Folders...")
        init()
    }

    fun getCloneOptions(): SparseCloneOptions = formPanel.buildCloneOptions()

    override fun getPreferredFocusedComponent(): JComponent = formPanel.getPreferredFocusedComponent()

    override fun doValidateAll(): List<ValidationInfo> = formPanel.validateAll()

    override fun createCenterPanel(): JComponent {
        formPanel.preferredSize = Dimension(JBUI.scale(560), JBUI.scale(260))
        return formPanel
    }
}
