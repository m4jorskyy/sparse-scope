package dev.sparsecheckout.git

import dev.sparsecheckout.model.ConeSelectionEngine
import dev.sparsecheckout.model.ConeSelectionState
import dev.sparsecheckout.model.DirectoryTree
import dev.sparsecheckout.model.DirtyFileEntry
import dev.sparsecheckout.model.DirtyRemovalCheck
import dev.sparsecheckout.model.QuickSparseState
import dev.sparsecheckout.model.SparseRepoMode
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path

/**
 * Pure parsers for Git command outputs (NUL-delimited ls-tree, sparse-checkout list,
 * porcelain status, ls-remote branches, partial-clone fallback detection, and
 * fast disk-level cone state probes).
 */
object GitOutputParsers {

    data class GitConfigCoreSparse(
        val sparseCheckout: Boolean? = null,
        val sparseCheckoutCone: Boolean? = null,
    )

    private val CORE_SECTION_REGEX = Regex("""^\[core]\s*(?:[#;].*)?$""", RegexOption.IGNORE_CASE)
    private val WARNING_LINE_REGEX = Regex("""^(?:remote:\s*)?warning:\s*.*""", RegexOption.IGNORE_CASE)

    fun parseLsTreeNullSeparated(rawBytes: ByteArray): List<String> {
        if (rawBytes.isEmpty()) return emptyList()
        val text = String(rawBytes, StandardCharsets.UTF_8)
        return text.split('\u0000')
            .mapNotNull { entry ->
                val normalized = DirectoryTree.normalizePath(entry)
                normalized.ifEmpty { null }
            }
    }

    fun parseSparseCheckoutList(lines: List<String>): Set<String> {
        val result = LinkedHashSet<String>()
        for (rawLine in lines) {
            val trimmed = rawLine.trim()
            if (trimmed.isEmpty()) continue
            // Ignore root-level patterns sometimes emitted in edge cases
            if (trimmed == "/*" || trimmed == "!/*/" || trimmed == "/") continue
            val normalized = DirectoryTree.normalizePath(trimmed)
            if (normalized.isNotEmpty()) {
                result.add(normalized)
            }
        }
        return result
    }

    /**
     * Parses `git status --porcelain=v1 -z -uall`.
     * Format: `XY PATH\0` (and for renames/copies `XY NEW_PATH\0OLD_PATH\0`).
     */
    fun parsePorcelainStatusNullSeparated(rawBytes: ByteArray): DirtyRemovalCheck {
        if (rawBytes.isEmpty()) return DirtyRemovalCheck.CLEAN
        val entries = String(rawBytes, StandardCharsets.UTF_8).split('\u0000')
        val trackedDirty = ArrayList<DirtyFileEntry>()
        val untracked = ArrayList<DirtyFileEntry>()

        var i = 0
        while (i < entries.size) {
            val record = entries[i]
            i++
            if (record.length < 4) continue
            val statusCode = record.substring(0, 2)
            val path = record.substring(3)

            // Rename/copy records consume an extra NUL-separated source path.
            if (statusCode[0] == 'R' || statusCode[0] == 'C' || statusCode[1] == 'R' || statusCode[1] == 'C') {
                i++
            }

            if (statusCode == "!!") continue // ignored
            if (statusCode == "??") {
                untracked.add(DirtyFileEntry(statusCode = statusCode, path = path, isUntracked = true))
            } else {
                trackedDirty.add(DirtyFileEntry(statusCode = statusCode, path = path, isUntracked = false))
            }
        }

        return DirtyRemovalCheck(
            trackedDirtyFiles = trackedDirty,
            untrackedFiles = untracked,
        )
    }

    fun isPartialCloneUnsupportedError(stderr: String): Boolean {
        val lower = stderr.lowercase()
        return "filtering not recognized" in lower ||
            "does not support --filter" in lower ||
            "filter" in lower && "not supported" in lower ||
            "invalid filter-spec" in lower ||
            "uploadpack.allowfilter" in lower
    }

    fun parseRemoteBranches(lines: List<String>): List<String> {
        val prefix = "refs/heads/"
        return lines.mapNotNull { line ->
            val tabIdx = line.indexOf('\t')
            if (tabIdx < 0) return@mapNotNull null
            val ref = line.substring(tabIdx + 1).trim()
            if (ref.startsWith(prefix)) ref.removePrefix(prefix) else null
        }.distinct().sorted()
    }

    fun deriveDirectoryNameFromUrl(url: String): String {
        val trimmed = url.trim().trimEnd('/', '\\')
        if (trimmed.isEmpty()) return ""
        val lastSeparator = maxOf(trimmed.lastIndexOf('/'), trimmed.lastIndexOf(':'))
        val segment = if (lastSeparator >= 0) trimmed.substring(lastSeparator + 1) else trimmed
        return segment.removeSuffix(".git").trim()
    }

    /**
     * Parses output of `git config --get-regexp <pattern>` (`<key> <value>` per line).
     * Keys are lowercased; later entries override earlier ones (matching Git precedence).
     */
    fun parseConfigGetRegexp(lines: List<String>): Map<String, String> {
        val result = LinkedHashMap<String, String>()
        for (rawLine in lines) {
            if (rawLine.isBlank()) continue
            val sep = rawLine.indexOfFirst { it == ' ' || it == '\t' }
            if (sep <= 0) continue
            val key = rawLine.substring(0, sep).trim().lowercase()
            val value = rawLine.substring(sep + 1).trim()
            if (key.isNotEmpty()) {
                result[key] = value
            }
        }
        return result
    }

    /**
     * Splits CLI path arguments into minimal chunks that fit safely within the OS command-line
     * byte budget so large selections run in as few `git` subprocess invocations as possible.
     */
    fun chunkPathsByByteBudget(paths: List<String>, maxBytes: Int): List<List<String>> {
        if (paths.isEmpty()) return emptyList()
        val effectiveBudget = maxOf(maxBytes, 1024)
        val chunks = ArrayList<List<String>>()
        var current = ArrayList<String>()
        var currentBytes = 0

        for (path in paths) {
            // Account for UTF-8 bytes + null/space separator & quoting overhead.
            val argBytes = path.toByteArray(StandardCharsets.UTF_8).size + 4
            if (current.isNotEmpty() && currentBytes + argBytes > effectiveBudget) {
                chunks.add(current)
                current = ArrayList()
                currentBytes = 0
            }
            current.add(path)
            currentBytes += argBytes
        }
        if (current.isNotEmpty()) {
            chunks.add(current)
        }
        return chunks
    }

    fun parseGitBool(raw: String?): Boolean? {
        return when (raw?.trim()?.lowercase()) {
            "true", "yes", "on", "1" -> true
            "false", "no", "off", "0" -> false
            else -> null
        }
    }

    /**
     * Parses `.git/info/sparse-checkout` directly when in `--cone` mode.
     * Returns the canonical set of active cone roots, or `null` if non-cone patterns are detected.
     */
    fun parseConeSparseCheckoutFile(lines: List<String>): Set<String>? {
        val includedDirs = LinkedHashSet<String>()
        val excludedChildrenParents = HashSet<String>()
        var hasRootCatchAll = false
        var hasRootDirExclusion = false

        for (rawLine in lines) {
            val line = rawLine.trimEnd('\r')
            if (line.isBlank() || line.startsWith("#")) continue
            if (line == "/*") {
                hasRootCatchAll = true
                continue
            }
            if (line == "!/*/") {
                hasRootDirExclusion = true
                continue
            }

            if (line.startsWith("!/") && line.endsWith("/*/")) {
                val rawInner = line.substring(2, line.length - 3)
                val unescaped = unescapeConePath(rawInner) ?: return null
                val normalized = DirectoryTree.normalizePath(unescaped)
                if (normalized.isEmpty()) return null
                excludedChildrenParents.add(normalized)
            } else if (line.startsWith("/") && line.endsWith("/") && line.length > 2) {
                val rawInner = line.substring(1, line.length - 1)
                val unescaped = unescapeConePath(rawInner) ?: return null
                val normalized = DirectoryTree.normalizePath(unescaped)
                if (normalized.isEmpty()) return null
                includedDirs.add(normalized)
            } else {
                // Any pattern outside cone directory syntax indicates non-cone mode.
                return null
            }
        }

        if (!hasRootCatchAll && !hasRootDirExclusion && (includedDirs.isNotEmpty() || excludedChildrenParents.isNotEmpty())) {
            return null
        }

        val activeRoots = includedDirs.filterTo(LinkedHashSet()) { it !in excludedChildrenParents }
        return ConeSelectionEngine.normalize(activeRoots)
    }

    /**
     * Parses `[core]` sparse-checkout flags from a Git config file (`.git/config` or `config.worktree`).
     */
    fun parseGitConfigCoreSparse(configContent: String): GitConfigCoreSparse {
        var inCoreSection = false
        var sparseCheckout: Boolean? = null
        var sparseCheckoutCone: Boolean? = null

        for (rawLine in configContent.lineSequence()) {
            val line = rawLine.trim()
            if (line.isEmpty() || line.startsWith("#") || line.startsWith(";")) continue
            if (line.startsWith("[")) {
                inCoreSection = CORE_SECTION_REGEX.matches(line)
                continue
            }
            if (!inCoreSection) continue

            val eqIdx = line.indexOf('=')
            val key: String
            val rawValue: String
            if (eqIdx < 0) {
                key = stripConfigComment(line).trim().lowercase()
                rawValue = "true"
            } else {
                key = line.substring(0, eqIdx).trim().lowercase()
                rawValue = stripConfigComment(line.substring(eqIdx + 1)).trim().removeSurrounding("\"")
            }

            when (key) {
                "sparsecheckout" -> sparseCheckout = parseGitBool(rawValue)
                "sparsecheckoutcone" -> sparseCheckoutCone = parseGitBool(rawValue)
            }
        }

        return GitConfigCoreSparse(
            sparseCheckout = sparseCheckout,
            sparseCheckoutCone = sparseCheckoutCone,
        )
    }

    /**
     * Resolves `(gitDir, commonGitDir)` for standard repositories, worktrees, and submodules
     * without spawning any external `git` subprocess.
     */
    fun resolveGitDirs(repoRoot: Path): Pair<Path, Path>? {
        val dotGit = repoRoot.resolve(".git")
        if (Files.isDirectory(dotGit)) {
            return dotGit to dotGit
        }
        if (Files.isRegularFile(dotGit)) {
            val firstLine = runCatching {
                Files.readAllLines(dotGit, StandardCharsets.UTF_8).firstOrNull { it.isNotBlank() }
            }.getOrNull()?.trim() ?: return null
            if (!firstLine.startsWith("gitdir:", ignoreCase = true)) return null
            val rawGitDir = firstLine.substringAfter(':').trim()
            if (rawGitDir.isEmpty()) return null
            val parsedPath = runCatching { Path.of(rawGitDir) }.getOrNull() ?: return null
            val gitDir = if (parsedPath.isAbsolute) parsedPath.normalize() else repoRoot.resolve(parsedPath).normalize()
            val commonDirFile = gitDir.resolve("commondir")
            val commonGitDir = if (Files.isRegularFile(commonDirFile)) {
                val rawCommon = runCatching {
                    Files.readString(commonDirFile, StandardCharsets.UTF_8).trim()
                }.getOrNull().orEmpty()
                if (rawCommon.isNotEmpty()) {
                    val commonPath = runCatching { Path.of(rawCommon) }.getOrNull()
                    if (commonPath != null) {
                        if (commonPath.isAbsolute) commonPath.normalize() else gitDir.resolve(commonPath).normalize()
                    } else {
                        gitDir
                    }
                } else {
                    gitDir
                }
            } else {
                gitDir
            }
            return gitDir to commonGitDir
        }
        return null
    }

    /**
     * Fast, subprocess-free disk probe of a repository's sparse-checkout state for instant
     * context-menu visibility checks (before or alongside the authoritative `git` cache).
     */
    fun readDiskSparseState(repoRoot: Path): QuickSparseState? {
        val (gitDir, commonGitDir) = resolveGitDirs(repoRoot) ?: return null

        var sparseCheckout: Boolean? = null
        var sparseCheckoutCone: Boolean? = null

        val configFiles = LinkedHashSet<Path>()
        configFiles.add(commonGitDir.resolve("config"))
        if (gitDir != commonGitDir) {
            configFiles.add(gitDir.resolve("config"))
        }
        configFiles.add(gitDir.resolve("config.worktree"))

        for (cfgFile in configFiles) {
            if (!Files.isRegularFile(cfgFile)) continue
            val content = runCatching { Files.readString(cfgFile, StandardCharsets.UTF_8) }.getOrNull() ?: continue
            val parsed = parseGitConfigCoreSparse(content)
            parsed.sparseCheckout?.let { sparseCheckout = it }
            parsed.sparseCheckoutCone?.let { sparseCheckoutCone = it }
        }

        if (sparseCheckout != true) {
            return QuickSparseState.DISABLED
        }
        if (sparseCheckoutCone == false) {
            return QuickSparseState.NON_CONE
        }

        val sparseFile = gitDir.resolve("info").resolve("sparse-checkout")
        if (!Files.isRegularFile(sparseFile)) {
            return QuickSparseState(SparseRepoMode.CONE, ConeSelectionState.EMPTY)
        }
        val lines = runCatching { Files.readAllLines(sparseFile, StandardCharsets.UTF_8) }.getOrNull()
            ?: return null
        val activeRoots = parseConeSparseCheckoutFile(lines) ?: return QuickSparseState.NON_CONE
        return QuickSparseState(SparseRepoMode.CONE, ConeSelectionState.fromRoots(activeRoots))
    }

    /**
     * Extracts genuine Git `warning:` lines from stderr so notifications can display them
     * cleanly without false positives from filenames containing the word `warning`.
     */
    fun extractWarningLines(stderr: String): List<String> {
        if (stderr.isBlank()) return emptyList()
        return stderr.lineSequence()
            .map { it.trim() }
            .filter { it.isNotEmpty() && WARNING_LINE_REGEX.matches(it) }
            .distinct()
            .toList()
    }

    private fun unescapeConePath(raw: String): String? {
        val sb = StringBuilder(raw.length)
        var i = 0
        while (i < raw.length) {
            val ch = raw[i]
            if (ch == '\\' && i + 1 < raw.length) {
                sb.append(raw[i + 1])
                i += 2
            } else if (ch == '*' || ch == '?' || ch == '[' || ch == ']') {
                // Unescaped glob metacharacter -> non-cone pattern.
                return null
            } else {
                sb.append(ch)
                i++
            }
        }
        return sb.toString()
    }

    private fun stripConfigComment(raw: String): String {
        var inQuotes = false
        var escaped = false
        for (i in raw.indices) {
            val ch = raw[i]
            if (escaped) {
                escaped = false
                continue
            }
            if (ch == '\\' && inQuotes) {
                escaped = true
                continue
            }
            if (ch == '"') {
                inQuotes = !inQuotes
                continue
            }
            if (!inQuotes && (ch == '#' || ch == ';')) {
                return raw.substring(0, i)
            }
        }
        return raw
    }
}
