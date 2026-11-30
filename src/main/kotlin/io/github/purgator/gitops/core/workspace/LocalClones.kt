package io.github.purgator.gitops.core.workspace

import java.io.File

/** A git working copy found on disk, read from its files without running git. */
class LocalClone(
    val dir: File,
    /** URLs of the remotes, `origin` first. */
    val remoteUrls: List<String>,
    /** Checked out branch, or null when `HEAD` is detached. */
    val branch: String?,
)

/** Finds the working copies of a directory, so the browser knows what is already cloned and where. */
object LocalClones {
    private val SKIPPED = setOf("node_modules", "bin", "obj", "target", "build", "dist", "packages")
    private val REMOTE_SECTION = Regex("""^\[remote\s+"(.+)"]$""")
    private const val MAX_DIRECTORIES = 20_000

    /**
     * Working copies under [root], at most [maxDepth] folders deep. A working copy is not searched for
     * nested ones, and hidden or build folders are skipped, which keeps the scan fast on large workspaces.
     */
    fun scan(root: File, maxDepth: Int = 6, cancelled: () -> Boolean = { false }): List<LocalClone> {
        val found = ArrayList<LocalClone>()
        var visited = 0
        val queue = ArrayDeque<Pair<File, Int>>()
        queue.add(root to 0)
        while (queue.isNotEmpty() && !cancelled() && visited < MAX_DIRECTORIES) {
            val (dir, depth) = queue.removeFirst()
            visited++
            val clone = read(dir)
            if (clone != null) {
                found += clone
                continue
            }
            if (depth >= maxDepth) continue
            val children = dir.listFiles { file -> file.isDirectory && !file.name.startsWith(".") && file.name !in SKIPPED } ?: continue
            children.sortedBy { it.name.lowercase() }.forEach { queue.add(it to depth + 1) }
        }
        return found
    }

    /** The working copy rooted at [dir], or null when [dir] is not one. */
    fun read(dir: File): LocalClone? {
        val gitDir = gitDir(dir) ?: return null
        // A linked worktree keeps its own HEAD but shares the configuration of the main repository.
        val common = File(gitDir, "commondir").takeIf { it.isFile }
            ?.let { runCatching { it.readText().trim() }.getOrNull() }
            ?.let { File(it).takeIf(File::isAbsolute) ?: File(gitDir, it) }
            ?: gitDir
        val head = runCatching { File(gitDir, "HEAD").readText().trim() }.getOrNull() ?: return null
        val config = runCatching { File(common, "config").readLines() }.getOrDefault(emptyList())
        return LocalClone(dir, remoteUrls(config), head.removePrefix("ref:").trim().takeIf { head.startsWith("ref:") }?.removePrefix("refs/heads/"))
    }

    private fun gitDir(dir: File): File? {
        val dotGit = File(dir, ".git")
        return when {
            dotGit.isDirectory -> dotGit
            // Worktrees and submodules hold a file pointing to the real git directory.
            dotGit.isFile -> runCatching { dotGit.readLines().firstOrNull { it.startsWith("gitdir:") } }.getOrNull()
                ?.removePrefix("gitdir:")?.trim()
                ?.let { File(it).takeIf(File::isAbsolute) ?: File(dir, it) }
                ?.takeIf { it.isDirectory }
            else -> null
        }
    }

    /** URLs of the `[remote "…"]` sections of a git config file, `origin` first. */
    fun remoteUrls(config: List<String>): List<String> {
        val urls = ArrayList<Pair<String, String>>()
        var remote: String? = null
        for (raw in config) {
            val line = raw.trim()
            if (line.startsWith("[")) {
                remote = REMOTE_SECTION.matchEntire(line)?.groupValues?.get(1)
                continue
            }
            val name = remote ?: continue
            if (line.substringBefore('=').trim().equals("url", ignoreCase = true) && '=' in line) {
                urls += name to line.substringAfter('=').trim().trim('"')
            }
        }
        return urls.sortedBy { it.first != "origin" }.map { it.second }
    }
}

/** What `git status --porcelain=v2 --branch` says about a working copy. */
data class WorkingCopyStatus(
    val branch: String? = null,
    val upstream: String? = null,
    val ahead: Int = 0,
    val behind: Int = 0,
    /** Tracked files are modified, staged or in conflict. */
    val dirty: Boolean = false,
) {
    val detached: Boolean get() = branch == null

    companion object {
        fun parse(lines: List<String>): WorkingCopyStatus {
            var status = WorkingCopyStatus()
            for (line in lines) {
                when {
                    line.startsWith("# branch.head ") -> status = status.copy(branch = line.substringAfter("# branch.head ").trim().takeUnless { it == "(detached)" })
                    line.startsWith("# branch.upstream ") -> status = status.copy(upstream = line.substringAfter("# branch.upstream ").trim())
                    line.startsWith("# branch.ab ") -> {
                        val parts = line.substringAfter("# branch.ab ").trim().split(' ')
                        status = status.copy(
                            ahead = parts.firstOrNull { it.startsWith("+") }?.drop(1)?.toIntOrNull() ?: 0,
                            behind = parts.firstOrNull { it.startsWith("-") }?.drop(1)?.toIntOrNull() ?: 0,
                        )
                    }
                    line.startsWith("1 ") || line.startsWith("2 ") || line.startsWith("u ") -> status = status.copy(dirty = true)
                }
            }
            return status
        }
    }
}

/**
 * The text of the browser's search field. Words are all required and compared without case; a word starting
 * with `-` or `!` excludes, and `*` / `?` are wildcards: `billing -test`, `acme.*.api`.
 */
class RepoQuery(text: String) {
    private class Term(val exclude: Boolean, val matcher: (String) -> Boolean)

    private val terms: List<Term> = text.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }.mapNotNull { raw ->
        val exclude = raw.length > 1 && (raw.startsWith("-") || raw.startsWith("!"))
        val word = (if (exclude) raw.drop(1) else raw).lowercase()
        if (word.isEmpty()) return@mapNotNull null
        if ('*' in word || '?' in word) {
            val regex = Regex(word.split('*').joinToString(".*") { part -> part.split('?').joinToString(".") { Regex.escape(it) } })
            Term(exclude) { regex.containsMatchIn(it) }
        } else {
            Term(exclude) { word in it }
        }
    }

    val isEmpty: Boolean get() = terms.isEmpty()

    fun matches(text: String): Boolean {
        val value = text.lowercase()
        return terms.all { it.matcher(value) != it.exclude }
    }
}

/**
 * Identity of a repository whatever the URL it was cloned from (HTTPS, SSH, the old `visualstudio.com`
 * address, …), or null when [url] is not a repository of [provider].
 */
fun repositoryKey(provider: io.github.purgator.gitops.core.provider.HostingProvider, serverUrls: List<String>, url: String): String? =
    io.github.purgator.gitops.core.util.GitUrl.parse(url)
        ?.let { provider.parseRemote(it, serverUrls) }
        ?.let { "${it.owner}/${it.project}/${it.name}".lowercase() }
