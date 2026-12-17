package dev.sparsecheckout.git

import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.diagnostic.logger
import com.intellij.openapi.project.Project
import dev.sparsecheckout.model.*
import git4idea.commands.*
import git4idea.config.GitExecutable
import git4idea.config.GitExecutableManager
import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import java.util.Collections

private val LOG = logger<GitSparseCheckoutService>()

/**
 * Resolves `git sparse-checkout` as a [GitCommand] across IntelliJ 2024.3+ through 2026.x.
 */
internal object GitSparseCommands {
    val SPARSE_CHECKOUT: GitCommand by lazy {
        // 1. Prefer the public constant when present on newer platform builds.
        runCatching {
            GitCommand::class.java.getField("SPARSE_CHECKOUT").get(null) as GitCommand
        }.getOrElse {
            // 2. Fall back to GitCommand.write("sparse-checkout") for 2024.3 builds if absent.
            val writeMethod = GitCommand::class.java.getDeclaredMethod("write", String::class.java)
            writeMethod.isAccessible = true
            writeMethod.invoke(null, "sparse-checkout") as GitCommand
        }
    }
}

/**
 * Executes Git sparse-checkout (--cone) operations through Git4Idea so that user Git path,
 * SSH askpass, credential helpers, and WSL configuration are inherited automatically.
 */
@Service(Service.Level.APP)
class GitSparseCheckoutService {

    companion object {
        private const val MAX_CACHED_TREES = 16
        private const val CLI_BATCH_SIZE = 150

        fun getInstance(): GitSparseCheckoutService = service()
    }

    private val treeCache: MutableMap<String, DirectoryTree> = Collections.synchronizedMap(
        object : LinkedHashMap<String, DirectoryTree>(MAX_CACHED_TREES + 1, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, DirectoryTree>?): Boolean {
                return size > MAX_CACHED_TREES
            }
        }
    )

    fun inspectRepository(project: Project, repoRoot: Path): SparseRepoSnapshot {
        val treeSha = resolveHeadTreeSha(project, repoRoot)
        val branchName = resolveCurrentBranch(project, repoRoot)

        if (treeSha == null) {
            return SparseRepoSnapshot(
                repoRoot = repoRoot,
                branchName = branchName,
                treeSha = null,
                mode = SparseRepoMode.EMPTY_REPO,
                directoryTree = DirectoryTree.EMPTY,
                activeConePaths = emptySet(),
            )
        }

        val directoryTree = loadDirectoryTree(project, repoRoot, treeSha)
        val sparseEnabled = readBoolConfig(project, repoRoot, "core.sparseCheckout") ?: false
        if (!sparseEnabled) {
            return SparseRepoSnapshot(
                repoRoot = repoRoot,
                branchName = branchName,
                treeSha = treeSha,
                mode = SparseRepoMode.DISABLED,
                directoryTree = directoryTree,
                activeConePaths = emptySet(),
            )
        }

        val coneEnabled = readBoolConfig(project, repoRoot, "core.sparseCheckoutCone") ?: true
        if (!coneEnabled) {
            return SparseRepoSnapshot(
                repoRoot = repoRoot,
                branchName = branchName,
                treeSha = treeSha,
                mode = SparseRepoMode.NON_CONE,
                directoryTree = directoryTree,
                activeConePaths = emptySet(),
            )
        }

        val activePaths = listSparseCheckoutDirectories(project, repoRoot)
        return SparseRepoSnapshot(
            repoRoot = repoRoot,
            branchName = branchName,
            treeSha = treeSha,
            mode = SparseRepoMode.CONE,
            directoryTree = directoryTree,
            activeConePaths = ConeSelectionEngine.normalize(activePaths),
        )
    }

    fun cloneMetadata(
        project: Project,
        options: SparseCloneOptions,
        onProgressLine: (String) -> Unit = {},
    ): CloneMetadataResult {
        val targetDir = options.targetDirectory
        Files.createDirectories(options.parentDirectory)

        var usedFilter = options.filter
        var fellBack = false

        val firstAttempt = runCloneCommand(project, options, usedFilter, onProgressLine)
        if (!firstAttempt.success()) {
            val stderr = firstAttempt.errorOutputAsJoinedString
            if (usedFilter != PartialCloneFilter.NONE && GitOutputParsers.isPartialCloneUnsupportedError(stderr)) {
                LOG.info("Remote server rejected --filter=${usedFilter.cliValue}; retrying standard sparse clone.")
                deleteDirectoryQuietly(targetDir)
                usedFilter = PartialCloneFilter.NONE
                fellBack = true
                val fallbackAttempt = runCloneCommand(project, options, usedFilter, onProgressLine)
                if (!fallbackAttempt.success()) {
                    deleteDirectoryQuietly(targetDir)
                    throw SparseCheckoutException(
                        message = "Git clone failed: ${fallbackAttempt.errorOutputAsJoinedString.ifBlank { "unknown error" }}",
                        stderr = fallbackAttempt.errorOutputAsJoinedString,
                    )
                }
            } else {
                deleteDirectoryQuietly(targetDir)
                throw SparseCheckoutException(
                    message = "Git clone failed: ${stderr.ifBlank { "unknown error" }}",
                    stderr = stderr,
                )
            }
        }

        val treeSha = resolveHeadTreeSha(project, targetDir)
        val directoryTree = if (treeSha != null) {
            loadDirectoryTree(project, targetDir, treeSha, remoteUrl = options.repositoryUrl)
        } else {
            LOG.warn("Could not resolve HEAD^{tree} after cloning metadata into $targetDir")
            DirectoryTree.EMPTY
        }
        LOG.info("Sparse metadata clone ready for $targetDir: treeSha=$treeSha, folders=${directoryTree.size}")

        return CloneMetadataResult(
            targetDirectory = targetDir,
            usedFilter = usedFilter,
            fellBackFromFilter = fellBack,
            directoryTree = directoryTree,
        )
    }

    fun finalizeSparseClone(
        project: Project,
        repoRoot: Path,
        selectedDirs: Set<String>,
        remoteUrl: String? = null,
        onProgressLine: (String) -> Unit = {},
    ) {
        val url = remoteUrl ?: resolveOriginUrl(project, repoRoot)
        runSparseInitCone(project, repoRoot, url)
        runSparseSet(project, repoRoot, selectedDirs, url, onProgressLine)

        val treeSha = resolveHeadTreeSha(project, repoRoot)
        if (treeSha != null) {
            val checkoutHandler = GitLineHandler(project, repoRoot.toFile(), GitCommand.CHECKOUT)
            if (!url.isNullOrBlank()) checkoutHandler.setUrl(url)
            checkoutHandler.addLineListener { line, _ ->
                if (line.isNotBlank()) onProgressLine(line.trim())
            }
            val checkoutResult = Git.getInstance().runCommand(checkoutHandler)
            if (!checkoutResult.success()) {
                throw SparseCheckoutException(
                    message = "Git checkout failed: ${checkoutResult.errorOutputAsJoinedString}",
                    stderr = checkoutResult.errorOutputAsJoinedString,
                )
            }
        }
    }

    fun listRemoteBranches(project: Project, repoUrl: String, workingDir: Path): List<String> {
        val handler = GitLineHandler(project, workingDir.toFile(), GitCommand.LS_REMOTE)
        handler.setSilent(true)
        handler.setUrl(repoUrl)
        handler.addParameters("--heads", repoUrl)
        val result = Git.getInstance().runCommand(handler)
        if (!result.success()) {
            throw SparseCheckoutException(
                message = "Could not fetch branches: ${result.errorOutputAsJoinedString}",
                stderr = result.errorOutputAsJoinedString,
            )
        }
        return GitOutputParsers.parseRemoteBranches(result.output)
    }

    fun checkDirtyBeforeRemoval(
        project: Project,
        repoRoot: Path,
        removedDirs: Set<String>,
    ): DirtyRemovalCheck {
        if (removedDirs.isEmpty()) return DirtyRemovalCheck.CLEAN
        val handler = createBinaryHandler(project, repoRoot, GitCommand.STATUS)
        handler.setSilent(true)
        handler.addParameters("--porcelain=v1", "-z", "-uall")
        handler.endOptions()
        handler.addParameters(removedDirs.sorted())

        val bytes = try {
            handler.run()
        } catch (e: Exception) {
            throw SparseCheckoutException("Failed to inspect git status before removing folders: ${e.message}", cause = e)
        }
        return GitOutputParsers.parsePorcelainStatusNullSeparated(bytes)
    }

    fun addSingleDirectory(
        project: Project,
        repoRoot: Path,
        directory: String,
        onProgressLine: (String) -> Unit = {},
    ) {
        val normalized = DirectoryTree.normalizePath(directory)
        if (normalized.isEmpty()) return
        val remoteUrl = resolveOriginUrl(project, repoRoot)
        runSparseAdd(project, repoRoot, setOf(normalized), remoteUrl, onProgressLine)
    }

    fun applySelection(
        project: Project,
        repoRoot: Path,
        diff: SelectionDiff,
        onProgressLine: (String) -> Unit = {},
    ): String {
        if (!diff.hasChanges) return ""
        val remoteUrl = resolveOriginUrl(project, repoRoot)
        return if (diff.isPurelyAdditive) {
            runSparseAdd(project, repoRoot, diff.addedPaths, remoteUrl, onProgressLine)
        } else {
            runSparseSet(project, repoRoot, diff.targetConePaths, remoteUrl, onProgressLine)
        }
    }

    fun enableSparseCheckout(
        project: Project,
        repoRoot: Path,
        selectedDirs: Set<String>,
        onProgressLine: (String) -> Unit = {},
    ): String {
        val remoteUrl = resolveOriginUrl(project, repoRoot)
        runSparseInitCone(project, repoRoot, remoteUrl)
        return runSparseSet(project, repoRoot, selectedDirs, remoteUrl, onProgressLine)
    }

    fun convertNonConeToCone(
        project: Project,
        repoRoot: Path,
        selectedDirs: Set<String>,
        onProgressLine: (String) -> Unit = {},
    ): String {
        return enableSparseCheckout(project, repoRoot, selectedDirs, onProgressLine)
    }

    fun resolveSparseCheckoutFile(project: Project, repoRoot: Path): Path? {
        val handler = GitLineHandler(project, repoRoot.toFile(), GitCommand.REV_PARSE)
        handler.setSilent(true)
        handler.addParameters("--git-path", "info/sparse-checkout")
        val result = Git.getInstance().runCommand(handler)
        if (!result.success()) return null
        val rel = result.outputAsJoinedString.trim()
        if (rel.isEmpty()) return null
        val path = Path.of(rel)
        return if (path.isAbsolute) path else repoRoot.resolve(path).normalize()
    }

    fun deleteDirectoryQuietly(dir: Path) {
        if (!Files.exists(dir)) return
        runCatching {
            Files.walk(dir).use { stream ->
                stream.sorted(Comparator.reverseOrder()).forEach { Files.deleteIfExists(it) }
            }
        }.onFailure {
            LOG.warn("Failed to clean up directory $dir", it)
        }
    }

    private fun runCloneCommand(
        project: Project,
        options: SparseCloneOptions,
        filter: PartialCloneFilter,
        onProgressLine: (String) -> Unit,
    ): GitCommandResult {
        val handler = GitLineHandler(project, options.parentDirectory.toFile(), GitCommand.CLONE)
        handler.setUrl(options.repositoryUrl)
        handler.addParameters("--progress", "--no-checkout", "--sparse")
        filter.cliValue?.let { handler.addParameters("--filter=$it") }
        options.branch?.trim()?.takeIf { it.isNotEmpty() }?.let {
            handler.addParameters("--branch", it)
        }
        options.depth?.takeIf { it > 0 }?.let {
            handler.addParameters("--depth", it.toString())
        }
        handler.endOptions()
        handler.addParameters(options.repositoryUrl, options.directoryName)
        handler.addLineListener { line, _ ->
            if (line.isNotBlank()) onProgressLine(line.trim())
        }
        return Git.getInstance().runCommand(handler)
    }

    private fun runSparseInitCone(project: Project, repoRoot: Path, remoteUrl: String?) {
        val handler = GitLineHandler(project, repoRoot.toFile(), GitSparseCommands.SPARSE_CHECKOUT)
        if (!remoteUrl.isNullOrBlank()) handler.setUrl(remoteUrl)
        handler.addParameters("init", "--cone")
        val result = Git.getInstance().runCommand(handler)
        if (!result.success()) {
            throw SparseCheckoutException(
                message = "Failed to initialize sparse-checkout (--cone): ${result.errorOutputAsJoinedString}",
                stderr = result.errorOutputAsJoinedString,
            )
        }
    }

    private fun runSparseAdd(
        project: Project,
        repoRoot: Path,
        dirs: Set<String>,
        remoteUrl: String?,
        onProgressLine: (String) -> Unit = {},
    ): String {
        val sorted = dirs.map(DirectoryTree::normalizePath).filter { it.isNotEmpty() }.sorted()
        if (sorted.isEmpty()) return ""

        val stderrCombined = StringBuilder()
        for (chunk in sorted.chunked(CLI_BATCH_SIZE)) {
            val handler = GitLineHandler(project, repoRoot.toFile(), GitSparseCommands.SPARSE_CHECKOUT)
            if (!remoteUrl.isNullOrBlank()) handler.setUrl(remoteUrl)
            handler.addParameters("add")
            handler.endOptions()
            handler.addParameters(chunk)
            handler.addLineListener { line, _ ->
                if (line.isNotBlank()) onProgressLine(line.trim())
            }
            val result = Git.getInstance().runCommand(handler)
            if (!result.success()) {
                throw SparseCheckoutException(
                    message = "Failed to add folders to sparse-checkout: ${result.errorOutputAsJoinedString}",
                    stderr = result.errorOutputAsJoinedString,
                )
            }
            if (result.errorOutputAsJoinedString.isNotBlank()) {
                if (stderrCombined.isNotEmpty()) stderrCombined.append('\n')
                stderrCombined.append(result.errorOutputAsJoinedString)
            }
        }
        return stderrCombined.toString()
    }

    private fun runSparseSet(
        project: Project,
        repoRoot: Path,
        dirs: Set<String>,
        remoteUrl: String?,
        onProgressLine: (String) -> Unit = {},
    ): String {
        val sorted = dirs.map(DirectoryTree::normalizePath).filter { it.isNotEmpty() }.sorted()
        val chunks = if (sorted.isEmpty()) listOf(emptyList()) else sorted.chunked(CLI_BATCH_SIZE)

        val firstChunk = chunks.first()
        val handler = GitLineHandler(project, repoRoot.toFile(), GitSparseCommands.SPARSE_CHECKOUT)
        if (!remoteUrl.isNullOrBlank()) handler.setUrl(remoteUrl)
        handler.addParameters("set", "--cone")
        if (firstChunk.isNotEmpty()) {
            handler.endOptions()
            handler.addParameters(firstChunk)
        }
        handler.addLineListener { line, _ ->
            if (line.isNotBlank()) onProgressLine(line.trim())
        }
        val result = Git.getInstance().runCommand(handler)
        if (!result.success()) {
            throw SparseCheckoutException(
                message = "Failed to update sparse-checkout set: ${result.errorOutputAsJoinedString}",
                stderr = result.errorOutputAsJoinedString,
            )
        }

        val stderrCombined = StringBuilder(result.errorOutputAsJoinedString)
        if (chunks.size > 1) {
            val remaining = chunks.drop(1).flatten().toSet()
            val extraStderr = runSparseAdd(project, repoRoot, remaining, remoteUrl, onProgressLine)
            if (extraStderr.isNotBlank()) {
                if (stderrCombined.isNotEmpty()) stderrCombined.append('\n')
                stderrCombined.append(extraStderr)
            }
        }
        return stderrCombined.toString()
    }

    private fun loadDirectoryTree(
        project: Project,
        repoRoot: Path,
        treeSha: String,
        remoteUrl: String? = null,
    ): DirectoryTree {
        treeCache[treeSha]?.let { return it }

        val paths = try {
            val handler = createBinaryHandler(project, repoRoot, GitCommand.LS_TREE)
            handler.setSilent(true)
            handler.addParameters("-r", "-d", "-z", "--name-only", treeSha)
            GitOutputParsers.parseLsTreeNullSeparated(handler.run())
        } catch (binaryError: Exception) {
            // Fallback through GitLineHandler with remoteUrl so treeless (--filter=tree:0) private repos can authenticate.
            LOG.warn("GitBinaryHandler ls-tree failed (${binaryError.message}); retrying with GitLineHandler.")
            val lineHandler = GitLineHandler(project, repoRoot.toFile(), GitCommand.LS_TREE)
            lineHandler.setSilent(true)
            val url = remoteUrl ?: resolveOriginUrl(project, repoRoot)
            if (!url.isNullOrBlank()) lineHandler.setUrl(url)
            lineHandler.addParameters("-r", "-d", "--name-only", treeSha)
            val result = Git.getInstance().runCommand(lineHandler)
            if (!result.success()) {
                throw SparseCheckoutException(
                    message = "Failed to list repository directories via git ls-tree: ${result.errorOutputAsJoinedString.ifBlank { binaryError.message ?: "unknown error" }}",
                    stderr = result.errorOutputAsJoinedString,
                    cause = binaryError,
                )
            }
            result.output.map(DirectoryTree::normalizePath).filter { it.isNotEmpty() }
        }

        val tree = DirectoryTree.fromPaths(paths)
        treeCache[treeSha] = tree
        return tree
    }

    private fun listSparseCheckoutDirectories(project: Project, repoRoot: Path): Set<String> {
        val handler = GitLineHandler(project, repoRoot.toFile(), GitSparseCommands.SPARSE_CHECKOUT)
        handler.setSilent(true)
        handler.addParameters("list")
        val result = Git.getInstance().runCommand(handler)
        if (!result.success()) {
            LOG.warn("git sparse-checkout list failed: ${result.errorOutputAsJoinedString}")
            return emptySet()
        }
        return GitOutputParsers.parseSparseCheckoutList(result.output)
    }

    private fun resolveHeadTreeSha(project: Project, repoRoot: Path): String? {
        for (ref in listOf("HEAD^{tree}", "origin/HEAD^{tree}")) {
            val handler = GitLineHandler(project, repoRoot.toFile(), GitCommand.REV_PARSE)
            handler.setSilent(true)
            handler.addParameters("--verify", "-q", ref)
            val result = Git.getInstance().runCommand(handler)
            val sha = if (result.success()) result.outputAsJoinedString.trim() else ""
            if (sha.isNotEmpty()) return sha
        }
        return null
    }

    private fun resolveCurrentBranch(project: Project, repoRoot: Path): String? {
        val handler = GitLineHandler(project, repoRoot.toFile(), GitCommand.REV_PARSE)
        handler.setSilent(true)
        handler.addParameters("--abbrev-ref", "HEAD")
        val result = Git.getInstance().runCommand(handler)
        if (!result.success()) return null
        return result.outputAsJoinedString.trim().ifEmpty { null }
    }

    private fun resolveOriginUrl(project: Project, repoRoot: Path): String? {
        val handler = GitLineHandler(project, repoRoot.toFile(), GitCommand.CONFIG)
        handler.setSilent(true)
        handler.addParameters("--get", "remote.origin.url")
        val result = Git.getInstance().runCommand(handler)
        if (!result.success()) return null
        return result.outputAsJoinedString.trim().ifEmpty { null }
    }

    private fun readBoolConfig(project: Project, repoRoot: Path, key: String): Boolean? {
        val handler = GitLineHandler(project, repoRoot.toFile(), GitCommand.CONFIG)
        handler.setSilent(true)
        handler.addParameters("--bool", "--get", key)
        val result = Git.getInstance().runCommand(handler)
        if (!result.success()) return null
        return when (result.outputAsJoinedString.trim().lowercase()) {
            "true" -> true
            "false" -> false
            else -> null
        }
    }

    /**
     * Bridges the IntelliJ 2024.3 (`File`) and 2025+/2026+ (`Path`) `GitBinaryHandler` constructors
     * so a single plugin binary runs cleanly across all supported IDE releases.
     */
    private fun createBinaryHandler(project: Project, repoRoot: Path, command: GitCommand): GitBinaryHandler {
        val executable = resolveExecutable(project, repoRoot)
        val pathCtor = runCatching {
            GitBinaryHandler::class.java.getConstructor(Path::class.java, GitExecutable::class.java, GitCommand::class.java)
        }.getOrNull()
        if (pathCtor != null) {
            return pathCtor.newInstance(repoRoot, executable, command)
        }
        val fileCtor = GitBinaryHandler::class.java.getConstructor(File::class.java, GitExecutable::class.java, GitCommand::class.java)
        return fileCtor.newInstance(repoRoot.toFile(), executable, command)
    }

    private fun resolveExecutable(project: Project, repoRoot: Path): GitExecutable {
        val manager = GitExecutableManager.getInstance()
        val pathMethod = runCatching {
            GitExecutableManager::class.java.getMethod("getExecutable", Project::class.java, Path::class.java)
        }.getOrNull()
        if (pathMethod != null) {
            return pathMethod.invoke(manager, project, repoRoot) as GitExecutable
        }
        val fileMethod = runCatching {
            GitExecutableManager::class.java.getMethod("getExecutable", Project::class.java, File::class.java)
        }.getOrNull()
        if (fileMethod != null) {
            return fileMethod.invoke(manager, project, repoRoot.toFile()) as GitExecutable
        }
        return manager.getExecutable(project)
    }
}
