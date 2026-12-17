package dev.sparsecheckout.git

import dev.sparsecheckout.model.DirectoryTree
import dev.sparsecheckout.model.DirtyFileEntry
import dev.sparsecheckout.model.DirtyRemovalCheck
import java.nio.charset.StandardCharsets

/**
 * Pure parsers for Git command outputs (NUL-delimited ls-tree, sparse-checkout list,
 * porcelain status, ls-remote branches, and partial-clone fallback detection).
 */
object GitOutputParsers {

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
}
