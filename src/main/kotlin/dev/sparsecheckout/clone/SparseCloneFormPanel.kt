package dev.sparsecheckout.clone

import com.intellij.dvcs.ui.CloneDvcsValidationUtils
import com.intellij.ide.impl.ProjectUtil
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.fileChooser.FileChooserDescriptorFactory
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.ComboBox
import com.intellij.openapi.ui.TextFieldWithBrowseButton
import com.intellij.openapi.ui.ValidationInfo
import com.intellij.ui.DocumentAdapter
import com.intellij.ui.components.JBCheckBox
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBTextField
import com.intellij.ui.dsl.builder.AlignX
import com.intellij.ui.dsl.builder.panel
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import dev.sparsecheckout.git.GitOutputParsers
import dev.sparsecheckout.git.GitSparseCheckoutService
import dev.sparsecheckout.model.PartialCloneFilter
import dev.sparsecheckout.model.SparseCloneOptions
import java.awt.BorderLayout
import java.nio.file.Files
import java.nio.file.Path
import javax.swing.*
import javax.swing.event.DocumentEvent

/**
 * Reusable Step-1 form for Sparse Checkout cloning, shared between:
 * - Get from VCS tab ([SparseCloneDialogExtension])
 * - Standalone dialog ([CloneSparseRepositoryAction])
 */
class SparseCloneFormPanel(
    private val project: Project,
    initialUrl: String? = null,
    private val onStateChanged: () -> Unit = {},
) : JPanel(BorderLayout()) {

    private val urlField = JBTextField()
    private val directoryField = TextFieldWithBrowseButton()
    private val filterComboBox = ComboBox(PartialCloneFilter.entries.toTypedArray())
    private val branchComboModel = DefaultComboBoxModel<String>()
    private val branchComboBox = ComboBox(branchComboModel)
    private val loadBranchesButton = JButton("Load")
    private val branchStatusLabel = JBLabel()
    private val shallowCheckBox = JBCheckBox("Shallow clone (--depth)")
    private val depthSpinner = JSpinner(SpinnerNumberModel(1, 1, 100_000, 1))

    private val defaultBaseDir: Path = resolveDefaultProjectsDir()
    private var directoryManuallyEdited = false
    private var updatingDirectoryProgrammatically = false

    init {
        configureFields()
        if (!initialUrl.isNullOrBlank()) {
            urlField.text = initialUrl.trim()
        }
        add(buildContent(), BorderLayout.CENTER)
    }

    fun getPreferredFocusedComponent(): JComponent = urlField

    fun isReadyForClone(): Boolean {
        return urlField.text.trim().isNotEmpty() && directoryField.text.trim().isNotEmpty()
    }

    fun validateAll(): List<ValidationInfo> {
        val errors = ArrayList<ValidationInfo>()
        val rawUrl = urlField.text.trim()
        if (rawUrl.isEmpty()) {
            errors.add(ValidationInfo("Repository URL cannot be empty.", urlField))
        } else if (!looksLikeValidRepoLocation(rawUrl)) {
            CloneDvcsValidationUtils.checkRepositoryURL(urlField, rawUrl)?.let { errors.add(it) }
        }

        val rawDir = directoryField.text.trim()
        if (rawDir.isEmpty()) {
            errors.add(ValidationInfo("Target directory cannot be empty.", directoryField.textField))
        } else {
            CloneDvcsValidationUtils.checkDirectory(rawDir, directoryField.textField as JComponent)?.let { errors.add(it) }
        }

        if (shallowCheckBox.isSelected) {
            val depth = (depthSpinner.value as? Number)?.toInt() ?: 0
            if (depth <= 0) {
                errors.add(ValidationInfo("Clone depth must be a positive integer.", depthSpinner))
            }
        }
        return errors
    }

    fun buildCloneOptions(): SparseCloneOptions {
        val targetPath = Path.of(directoryField.text.trim()).toAbsolutePath().normalize()
        val parent = targetPath.parent ?: defaultBaseDir
        val dirName = targetPath.fileName?.toString()
            ?: GitOutputParsers.deriveDirectoryNameFromUrl(urlField.text).ifEmpty { "repository" }

        val branchText = (branchComboBox.editor?.item?.toString() ?: branchComboBox.selectedItem?.toString()).orEmpty().trim()
        val depthValue = if (shallowCheckBox.isSelected) (depthSpinner.value as? Number)?.toInt() else null

        return SparseCloneOptions(
            repositoryUrl = urlField.text.trim(),
            parentDirectory = parent,
            directoryName = dirName,
            filter = (filterComboBox.selectedItem as? PartialCloneFilter) ?: PartialCloneFilter.BLOB_NONE,
            branch = branchText.ifEmpty { null },
            depth = depthValue,
        )
    }

    private fun configureFields() {
        urlField.emptyText.text = "https://github.com/org/monorepo.git or git@host:org/repo.git"
        directoryField.text = defaultBaseDir.toString()
        directoryField.addBrowseFolderListener(
            project,
            FileChooserDescriptorFactory.createSingleFolderDescriptor()
                .withTitle("Select Target Directory")
                .withDescription("Choose where to clone the sparse-checkout repository"),
        )

        filterComboBox.selectedItem = PartialCloneFilter.BLOB_NONE
        branchComboBox.isEditable = true
        (branchComboBox.editor.editorComponent as? JBTextField)?.emptyText?.text = "Default remote branch"

        branchStatusLabel.foreground = UIUtil.getContextHelpForeground()
        branchStatusLabel.font = JBUI.Fonts.smallFont()

        depthSpinner.isEnabled = false
        shallowCheckBox.addActionListener {
            depthSpinner.isEnabled = shallowCheckBox.isSelected
        }

        urlField.document.addDocumentListener(object : DocumentAdapter() {
            override fun textChanged(e: DocumentEvent) {
                if (!directoryManuallyEdited) {
                    val derived = GitOutputParsers.deriveDirectoryNameFromUrl(urlField.text)
                    updatingDirectoryProgrammatically = true
                    try {
                        directoryField.text = if (derived.isNotEmpty()) {
                            defaultBaseDir.resolve(derived).toString()
                        } else {
                            defaultBaseDir.toString()
                        }
                    } finally {
                        updatingDirectoryProgrammatically = false
                    }
                }
                onStateChanged()
            }
        })

        directoryField.textField.document.addDocumentListener(object : DocumentAdapter() {
            override fun textChanged(e: DocumentEvent) {
                if (!updatingDirectoryProgrammatically) {
                    directoryManuallyEdited = true
                }
                onStateChanged()
            }
        })

        loadBranchesButton.toolTipText = "Query remote branches using git ls-remote --heads"
        loadBranchesButton.addActionListener { loadRemoteBranches() }
    }

    private fun buildContent(): JComponent {
        return panel {
            row("URL:") {
                cell(urlField)
                    .align(AlignX.FILL)
                    .resizableColumn()
            }
            row("Directory:") {
                cell(directoryField)
                    .align(AlignX.FILL)
                    .resizableColumn()
            }
            row {
                comment("Step 1 downloads Git metadata (--no-checkout --sparse). Step 2 lets you search (Ctrl+F) and pick initial folders before opening the project.")
            }

            collapsibleGroup("Advanced Options", indent = false) {
                row("Partial clone:") {
                    cell(filterComboBox)
                        .align(AlignX.FILL)
                        .comment("Falls back automatically to full clone if the remote server does not support --filter.")
                }
                row("Branch:") {
                    cell(branchComboBox)
                        .align(AlignX.FILL)
                        .resizableColumn()
                    cell(loadBranchesButton)
                }
                row("") {
                    cell(branchStatusLabel)
                }
                row {
                    cell(shallowCheckBox)
                    cell(depthSpinner)
                }
            }.apply {
                expanded = false
            }
        }.apply {
            border = JBUI.Borders.empty(8, 12)
        }
    }

    private fun loadRemoteBranches() {
        val url = urlField.text.trim()
        if (url.isEmpty()) {
            branchStatusLabel.text = "Enter a repository URL first."
            return
        }
        loadBranchesButton.isEnabled = false
        branchStatusLabel.text = "Loading remote branches..."

        val workDir = if (Files.isDirectory(defaultBaseDir)) defaultBaseDir else Path.of(System.getProperty("user.home"))
        val modality = ModalityState.stateForComponent(this)
        ApplicationManager.getApplication().executeOnPooledThread {
            try {
                val branches = GitSparseCheckoutService.getInstance().listRemoteBranches(project, url, workDir)
                ApplicationManager.getApplication().invokeLater(
                    {
                        loadBranchesButton.isEnabled = true
                        val current = branchComboBox.editor?.item?.toString().orEmpty()
                        branchComboModel.removeAllElements()
                        branches.forEach { branchComboModel.addElement(it) }
                        if (current.isNotBlank()) {
                            branchComboBox.editor.item = current
                        } else if (branches.isNotEmpty()) {
                            branchComboBox.selectedIndex = -1
                        }
                        branchStatusLabel.text = "Loaded ${branches.size} remote ${if (branches.size == 1) "branch" else "branches"}."
                    },
                    modality,
                )
            } catch (e: Exception) {
                ApplicationManager.getApplication().invokeLater(
                    {
                        loadBranchesButton.isEnabled = true
                        branchStatusLabel.text = e.message?.lines()?.firstOrNull() ?: "Failed to load remote branches."
                    },
                    modality,
                )
            }
        }
    }

    private fun looksLikeValidRepoLocation(rawUrl: String): Boolean {
        if (rawUrl.startsWith("file://")) return true
        val asPath = runCatching { Path.of(rawUrl) }.getOrNull()
        if (asPath != null && Files.exists(asPath)) return true
        return CloneDvcsValidationUtils.isRepositoryUrlValid(rawUrl)
    }

    private fun resolveDefaultProjectsDir(): Path {
        val base = runCatching { Path.of(ProjectUtil.getBaseDir()) }.getOrNull()
        return base ?: Path.of(System.getProperty("user.home"))
    }
}
