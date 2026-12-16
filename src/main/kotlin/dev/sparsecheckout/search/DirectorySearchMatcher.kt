package dev.sparsecheckout.search

import dev.sparsecheckout.model.DirectoryTree

data class PathMatch(
    val path: String,
    val matchedIndices: IntArray,
    val score: Int,
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is PathMatch) return false
        return path == other.path && score == other.score && matchedIndices.contentEquals(other.matchedIndices)
    }

    override fun hashCode(): Int {
        var result = path.hashCode()
        result = 31 * result + matchedIndices.contentHashCode()
        result = 31 * result + score
        return result
    }
}

/**
 * Matches folder paths against user queries in `Ctrl+F`.
 * Supports:
 * - Multi-token queries separated by whitespace (AND semantics), e.g. "svc billing"
 * - Path fragment matching (case-insensitive), e.g. "services/bill"
 * - Subsequence fallback inside the folder name, e.g. "ordsvc" -> "order-service"
 */
object DirectorySearchMatcher {

    fun match(path: String, rawQuery: String): PathMatch? {
        val tokens = rawQuery.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }
        if (tokens.isEmpty()) return null

        val lowerPath = path.lowercase()
        val nameStart = path.lastIndexOf('/') + 1
        val lowerName = lowerPath.substring(nameStart)

        val matched = BooleanArray(path.length)
        var totalScore = 0

        for (token in tokens) {
            val lowerToken = token.lowercase()
            val nameIdx = lowerName.indexOf(lowerToken)
            if (nameIdx >= 0) {
                val absStart = nameStart + nameIdx
                for (i in absStart until absStart + lowerToken.length) {
                    matched[i] = true
                }
                totalScore += if (nameIdx == 0) 100 else 75
                if (lowerName == lowerToken) totalScore += 50
                continue
            }

            val pathIdx = lowerPath.indexOf(lowerToken)
            if (pathIdx >= 0) {
                for (i in pathIdx until pathIdx + lowerToken.length) {
                    matched[i] = true
                }
                totalScore += if (pathIdx == 0 || lowerPath[pathIdx - 1] == '/') 60 else 40
                continue
            }

            // Subsequence match on folder name only (avoids noisy cross-path false positives).
            if ('/' !in lowerToken) {
                val subIndices = findSubsequence(lowerName, lowerToken)
                if (subIndices != null) {
                    for (localIdx in subIndices) {
                        matched[nameStart + localIdx] = true
                    }
                    totalScore += 20
                    continue
                }
            }

            return null
        }

        val indices = IntArray(matched.count { it })
        var cursor = 0
        for (i in matched.indices) {
            if (matched[i]) indices[cursor++] = i
        }
        return PathMatch(path = path, matchedIndices = indices, score = totalScore)
    }

    fun search(tree: DirectoryTree, query: String): Map<String, PathMatch> {
        val trimmed = query.trim()
        if (trimmed.isEmpty()) return emptyMap()
        val matches = LinkedHashMap<String, PathMatch>()
        for (path in tree.allPaths) {
            val m = match(path, trimmed)
            if (m != null) {
                matches[path] = m
            }
        }
        return matches
    }

    private fun findSubsequence(text: String, pattern: String): IntArray? {
        if (pattern.isEmpty() || pattern.length > text.length) return null
        val indices = IntArray(pattern.length)
        var pIdx = 0
        for (tIdx in text.indices) {
            if (text[tIdx] == pattern[pIdx]) {
                indices[pIdx++] = tIdx
                if (pIdx == pattern.length) return indices
            }
        }
        return null
    }
}
