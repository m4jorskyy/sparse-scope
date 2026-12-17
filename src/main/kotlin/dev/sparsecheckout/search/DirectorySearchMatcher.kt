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
 * Matches folder paths against `Ctrl+F` queries.
 *
 * Supports searching multiple folders at once (OR semantics) separated by spaces, commas (`,`),
 * semicolons (`;`), or newlines — e.g.:
 * - `billing orders auth`
 * - `services/billing, libs/core`
 * - `auth; payments; ledger`
 * - `"shared utils" billing` (double-quoted phrases preserve spaces inside a single term)
 *
 * Within each term, matches case-insensitively by:
 * 1. Substring in the folder's own name (highest score)
 * 2. Substring in the full path (e.g. `services/bill`)
 * 3. Word-boundary subsequence in the folder name (e.g. `ordsvc` -> `order-service`)
 */
object DirectorySearchMatcher {

    fun parseTerms(rawQuery: String): List<String> {
        val terms = ArrayList<String>()
        val current = StringBuilder()
        var inQuotes = false

        fun flush() {
            val token = current.toString().trim()
            if (token.isNotEmpty()) {
                terms.add(token)
            }
            current.setLength(0)
        }

        for (ch in rawQuery) {
            when {
                ch == '"' -> {
                    inQuotes = !inQuotes
                }
                !inQuotes && (ch.isWhitespace() || ch == ',' || ch == ';') -> {
                    flush()
                }
                else -> {
                    current.append(ch)
                }
            }
        }
        flush()
        return terms
    }

    fun match(path: String, rawQuery: String): PathMatch? {
        val terms = parseTerms(rawQuery)
        if (terms.isEmpty()) return null
        return matchTerms(path, terms)
    }

    fun search(tree: DirectoryTree, query: String): Map<String, PathMatch> {
        val terms = parseTerms(query)
        if (terms.isEmpty()) return emptyMap()
        val matches = LinkedHashMap<String, PathMatch>()
        for (path in tree.allPaths) {
            val m = matchTerms(path, terms)
            if (m != null) {
                matches[path] = m
            }
        }
        return matches
    }

    private fun matchTerms(path: String, terms: List<String>): PathMatch? {
        val lowerPath = path.lowercase()
        val nameStart = path.lastIndexOf('/') + 1
        val lowerName = lowerPath.substring(nameStart)

        val matched = BooleanArray(path.length)
        var bestScore = 0
        var matchedTermCount = 0

        for (term in terms) {
            val lowerTerm = term.lowercase().trim('/')
            if (lowerTerm.isEmpty()) continue

            val nameIdx = lowerName.indexOf(lowerTerm)
            if (nameIdx >= 0) {
                val absStart = nameStart + nameIdx
                for (i in absStart until absStart + lowerTerm.length) {
                    matched[i] = true
                }
                var score = if (nameIdx == 0) 100 else 75
                if (lowerName == lowerTerm) score += 50
                bestScore = maxOf(bestScore, score)
                matchedTermCount++
                continue
            }

            val pathIdx = lowerPath.indexOf(lowerTerm)
            if (pathIdx >= 0) {
                for (i in pathIdx until pathIdx + lowerTerm.length) {
                    matched[i] = true
                }
                val score = if (pathIdx == 0 || lowerPath[pathIdx - 1] == '/') 60 else 40
                bestScore = maxOf(bestScore, score)
                matchedTermCount++
                continue
            }

            // Subsequence fallback in folder name only, anchored on a word boundary to avoid noisy hits.
            if ('/' !in lowerTerm && lowerTerm.length >= 3) {
                val subIndices = findWordBoundarySubsequence(lowerName, lowerTerm)
                if (subIndices != null) {
                    for (localIdx in subIndices) {
                        matched[nameStart + localIdx] = true
                    }
                    bestScore = maxOf(bestScore, 20)
                    matchedTermCount++
                }
            }
        }

        if (matchedTermCount == 0) return null

        val indices = IntArray(matched.count { it })
        var cursor = 0
        for (i in matched.indices) {
            if (matched[i]) indices[cursor++] = i
        }
        return PathMatch(path = path, matchedIndices = indices, score = bestScore + (matchedTermCount - 1) * 15)
    }

    private fun findWordBoundarySubsequence(text: String, pattern: String): IntArray? {
        if (pattern.isEmpty() || pattern.length > text.length) return null
        val firstChar = pattern[0]
        var startPos = -1
        for (i in text.indices) {
            if (text[i] == firstChar && isWordBoundary(text, i)) {
                startPos = i
                break
            }
        }
        if (startPos < 0) return null

        val indices = IntArray(pattern.length)
        var pIdx = 0
        for (tIdx in startPos until text.length) {
            if (text[tIdx] == pattern[pIdx]) {
                indices[pIdx++] = tIdx
                if (pIdx == pattern.length) return indices
            }
        }
        return null
    }

    private fun isWordBoundary(text: String, index: Int): Boolean {
        if (index == 0) return true
        val prev = text[index - 1]
        return prev == '-' || prev == '_' || prev == '.' || prev == ' '
    }
}
