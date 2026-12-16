package dev.sparsecheckout.model

/**
 * Immutable, memory-efficient directory hierarchy built from `git ls-tree -r -d`.
 * Paths use forward slashes with no leading or trailing slash (e.g. "services/billing/api").
 */
class DirectoryTree private constructor(
    val allPaths: List<String>,
    private val pathSet: Set<String>,
    private val childrenByParent: Map<String, List<String>>,
) {
    val size: Int get() = allPaths.size
    val isEmpty: Boolean get() = allPaths.isEmpty()

    fun contains(path: String): Boolean = path in pathSet

    fun rootChildren(): List<String> = childrenByParent[""].orEmpty()

    fun childrenOf(path: String): List<String> = childrenByParent[path].orEmpty()

    fun hasChildren(path: String): Boolean = childrenByParent[path]?.isNotEmpty() == true

    companion object {
        val EMPTY = DirectoryTree(emptyList(), emptySet(), emptyMap())

        private val PATH_COMPARATOR = Comparator<String> { a, b ->
            val cmp = a.compareTo(b, ignoreCase = true)
            if (cmp != 0) cmp else a.compareTo(b)
        }

        fun normalizePath(raw: String): String {
            var p = raw.trim().replace('\\', '/')
            while (p.startsWith("/")) p = p.substring(1)
            while (p.endsWith("/")) p = p.substring(0, p.length - 1)
            if (p == ".") return ""
            return p
        }

        fun parentOf(path: String): String {
            val idx = path.lastIndexOf('/')
            return if (idx < 0) "" else path.substring(0, idx)
        }

        fun nameOf(path: String): String {
            val idx = path.lastIndexOf('/')
            return if (idx < 0) path else path.substring(idx + 1)
        }

        fun isAncestor(ancestor: String, descendant: String): Boolean {
            if (ancestor.isEmpty()) return descendant.isNotEmpty()
            return descendant.length > ancestor.length &&
                descendant.startsWith(ancestor) &&
                descendant[ancestor.length] == '/'
        }

        fun ancestorsOf(path: String): List<String> {
            if (path.isEmpty()) return emptyList()
            val result = ArrayList<String>()
            var idx = path.indexOf('/')
            while (idx >= 0) {
                result.add(path.substring(0, idx))
                idx = path.indexOf('/', idx + 1)
            }
            return result
        }

        fun fromPaths(rawPaths: Iterable<String>): DirectoryTree {
            val all = LinkedHashSet<String>()
            for (raw in rawPaths) {
                val normalized = normalizePath(raw)
                if (normalized.isEmpty()) continue
                var current = normalized
                while (current.isNotEmpty() && all.add(current)) {
                    current = parentOf(current)
                }
            }
            if (all.isEmpty()) return EMPTY

            val sortedAll = all.sortedWith(PATH_COMPARATOR)
            val childrenMap = HashMap<String, MutableList<String>>()
            for (path in sortedAll) {
                val parent = parentOf(path)
                childrenMap.computeIfAbsent(parent) { ArrayList() }.add(path)
            }
            return DirectoryTree(
                allPaths = sortedAll,
                pathSet = all,
                childrenByParent = childrenMap,
            )
        }
    }
}
