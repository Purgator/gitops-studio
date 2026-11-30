package io.github.purgator.gitops.core.workspace

/** How cloned repositories are spread over sub-folders of the workspace directory. */
enum class FolderLayout(val byOwner: Boolean, val byPrefix: Boolean) {
    /** Every repository directly in the workspace directory. */
    FLAT(false, false),

    /** One folder per owner (Azure DevOps project, GitLab group, …). */
    OWNER(true, false),

    /** Folders named after what repository names start with: `Acme.Billing.Api` and `Acme.Billing.Web` go to `Acme.Billing`. */
    PREFIX(false, true),

    /** Owner folders, each one split by name prefix. */
    OWNER_PREFIX(true, true);

    companion object {
        fun of(name: String): FolderLayout = entries.firstOrNull { it.name == name } ?: OWNER_PREFIX
    }
}

/**
 * Decides in which folder each repository is cloned. The plan is computed over every repository of the
 * account, not over a selection, so a repository always lands in the same place whatever is cloned with it.
 */
object FolderPlanner {
    /** A repository to place: [owner] may hold several levels separated by `/` (GitLab sub-groups). */
    data class Item(val key: String, val owner: String, val name: String)

    private val TOKEN = Regex("[^.\\-_ ]+")
    private val INVALID = Regex("[<>:\"/\\\\|?*\\x00-\\x1f]")

    /**
     * Folders, relative to the workspace directory, in which each repository is cloned (the repository's
     * own folder excluded). Keys are [Item.key].
     */
    fun plan(items: List<Item>, layout: FolderLayout, minGroup: Int = 2, maxDepth: Int = 2): Map<String, List<String>> {
        val result = HashMap<String, List<String>>()
        val scopes = if (layout.byOwner) items.groupBy { it.owner.lowercase() }.values else listOf(items)
        for (scope in scopes) {
            val groups = if (layout.byPrefix) prefixGroups(scope.map { it.name }, minGroup, maxDepth) else emptyMap()
            for (item in scope) {
                val owner = if (layout.byOwner) ownerSegments(item.owner) else emptyList()
                result[item.key] = owner + groups[item.name].orEmpty()
            }
        }
        // Two repositories of the same name in different owners would share a folder: tell them apart by owner.
        if (!layout.byOwner) {
            items.groupBy { (result.getValue(it.key) + sanitize(it.name)).joinToString("/").lowercase() }.values
                .filter { it.size > 1 }
                .flatten()
                .forEach { result[it.key] = ownerSegments(it.owner) + result.getValue(it.key) }
        }
        return result
    }

    /**
     * Groups names by the words they start with. Words are separated by `.`, `-`, `_` or a space and compared
     * without case. A group needs [minGroup] names; a prefix shared by every name creates no folder, since it
     * would only add a level. Returns, for the names that belong to a group, the chain of group folders.
     */
    fun prefixGroups(names: List<String>, minGroup: Int = 2, maxDepth: Int = 2): Map<String, List<String>> {
        val result = HashMap<String, List<String>>()
        val entries = names.distinct().map { name -> Entry(name, TOKEN.findAll(name).toList()) }
        group(entries, 0, emptyList(), minGroup.coerceAtLeast(2), maxDepth, true, result)
        return result
    }

    private class Entry(val name: String, val tokens: List<MatchResult>) {
        fun token(index: Int): String = tokens[index].value.lowercase()

        /** The name up to the end of its [count]-th word, separators included. */
        fun prefix(count: Int): String = name.substring(0, tokens[count - 1].range.last + 1)
    }

    private fun group(
        entries: List<Entry>,
        from: Int,
        path: List<String>,
        minGroup: Int,
        levelsLeft: Int,
        top: Boolean,
        result: MutableMap<String, List<String>>,
    ) {
        if (levelsLeft <= 0) return
        val buckets = entries.filter { it.tokens.size > from }.groupBy { it.token(from) }
        for (bucket in buckets.values) {
            if (bucket.size < minGroup) continue
            // Extend the prefix as long as every name of the bucket shares the next word too.
            var length = from + 1
            while (bucket.all { it.tokens.size > length } && bucket.map { it.token(length) }.distinct().size == 1) length++
            val sample = bucket.minBy { it.name }
            if (top && bucket.size == entries.size) {
                group(bucket, length, path, minGroup, levelsLeft, false, result)
                continue
            }
            val folder = path + sanitize(sample.prefix(length))
            bucket.forEach { result[it.name] = folder }
            group(bucket, length, folder, minGroup, levelsLeft - 1, false, result)
        }
    }

    private fun ownerSegments(owner: String): List<String> = owner.split('/').map(::sanitize).filter { it.isNotEmpty() }

    /** A name usable as a folder on every operating system. */
    fun sanitize(name: String): String = name.replace(INVALID, "_").trim().trimEnd('.', ' ')
}
