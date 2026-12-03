package io.github.purgator.gitops.git

import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.progress.ProcessCanceledException
import com.intellij.openapi.progress.ProgressIndicator
import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.progress.Task
import com.intellij.openapi.progress.util.ProgressWrapper
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.Computable
import com.intellij.util.concurrency.AppExecutorUtil
import git4idea.commands.Git
import git4idea.commands.GitCommand
import git4idea.commands.GitLineHandler
import git4idea.commands.GitLineHandlerListener
import io.github.purgator.gitops.core.util.GitUrl
import io.github.purgator.gitops.core.util.userMessage
import io.github.purgator.gitops.core.workspace.WorkingCopyStatus
import java.io.File
import java.io.IOException
import java.util.concurrent.atomic.AtomicInteger

/**
 * Lets git authenticate over HTTPS with the credential of an account, so that cloning a hundred
 * repositories never asks for a password. The header is handed to git through its environment
 * (never on the command line) and only applies to URLs under [scope].
 */
class GitAuth(val scope: String, val authorization: String) {
    fun environment(): Map<String, String> = mapOf(
        "GIT_CONFIG_COUNT" to "1",
        "GIT_CONFIG_KEY_0" to "http.$scope.extraheader",
        "GIT_CONFIG_VALUE_0" to "Authorization: $authorization",
    )

    companion object {
        /**
         * The narrowest URL prefix covering [repositoryUrl] on the server of the account: the organisation
         * for Azure DevOps, the host elsewhere. Null for anything but HTTP(S), where a header means nothing.
         */
        fun scope(repositoryUrl: String, serverUrl: String): String? {
            val url = GitUrl.parse(repositoryUrl)?.takeIf { it.scheme == "https" || it.scheme == "http" } ?: return null
            val base = url.scheme + "://" + url.host + (url.port?.let { ":$it" } ?: "")
            val server = GitUrl.normalizeServerUrl(serverUrl)
            val serverPath = server.substringAfter("://").substringAfter('/', "").trim('/')
            val underServer = GitUrl.hostOf(server) == url.host && serverPath.isNotEmpty() &&
                ("${url.path}/").startsWith("$serverPath/", ignoreCase = true)
            return if (underServer) "$base/${url.path.take(serverPath.length)}" else base
        }
    }
}

/** Git commands run on plain directories, which need not belong to the open project. All blocking. */
object BulkGit {
    private val PROGRESS = Regex("""^(?:remote: )?([A-Za-z][A-Za-z ]+):\s+(\d+)%""")

    /** Runs git in [dir] and returns its standard output. [urls] are the remotes the command talks to, if any. */
    @Throws(IOException::class)
    fun run(
        project: Project?,
        dir: File,
        command: GitCommand,
        args: List<String>,
        urls: List<String> = emptyList(),
        auth: GitAuth? = null,
        silent: Boolean = false,
        onLine: ((String) -> Unit)? = null,
    ): List<String> {
        val handler = GitLineHandler(project?.takeUnless { it.isDefault || it.isDisposed }, dir, command)
        handler.setSilent(silent)
        handler.addParameters(args)
        if (urls.isNotEmpty()) handler.setUrls(urls)
        auth?.environment()?.forEach { (name, value) -> handler.addCustomEnvironmentVariable(name, value) }
        if (onLine != null) handler.addLineListener(GitLineHandlerListener { line, _ -> onLine(line) })
        val result = Git.getInstance().runCommand(handler)
        if (!result.success()) throw IOException(failure(result.errorOutput + result.output, command, result.exitCode))
        return result.output
    }

    /** The most telling line of what git printed: its `fatal:` / `error:` line when there is one. */
    private fun failure(lines: List<String>, command: GitCommand, exitCode: Int): String {
        val useful = lines.map { it.trim() }.filter { it.isNotEmpty() && !PROGRESS.containsMatchIn(it) }
        val line = useful.firstOrNull { it.startsWith("fatal:") || it.startsWith("error:") } ?: useful.lastOrNull()
        return line?.removePrefix("fatal:")?.removePrefix("error:")?.trim()?.replaceFirstChar { it.uppercase() }
            ?: "git ${command.name()} failed ($exitCode)"
    }

    private fun succeeds(project: Project?, dir: File, command: GitCommand, vararg args: String): Boolean =
        runCatching { run(project, dir, command, args.toList(), silent = true) }.isSuccess

    /** Clones [url] into `parent/name`. [onProgress] receives texts such as `Receiving objects 42%`. */
    @Throws(IOException::class)
    fun clone(project: Project?, parent: File, name: String, url: String, auth: GitAuth?, onProgress: (String) -> Unit) {
        run(project, parent, GitCommand.CLONE, listOf("--progress", url, name), listOf(url), auth) { line ->
            PROGRESS.find(line)?.let { onProgress("${it.groupValues[1].lowercase()} ${it.groupValues[2]}%") }
        }
    }

    fun isRepository(dir: File): Boolean = File(dir, ".git").exists()

    /** Turns [dir] into a git repository, on the branch the user's git configuration names. */
    @Throws(IOException::class)
    fun init(project: Project?, dir: File) {
        run(project, dir, GitCommand.INIT, emptyList())
    }

    /** False for a repository that was just created. */
    fun hasCommits(project: Project?, dir: File): Boolean =
        succeeds(project, dir, GitCommand.REV_PARSE, "--verify", "--quiet", "HEAD")

    /** The branch checked out, also before its first commit; null on a detached HEAD. */
    fun currentBranch(project: Project?, dir: File): String? =
        runCatching { run(project, dir, GitCommand.BRANCH, listOf("--show-current"), silent = true) }.getOrNull()
            ?.firstOrNull()?.trim()?.takeIf { it.isNotEmpty() }

    fun remotes(project: Project?, dir: File): List<String> =
        runCatching { run(project, dir, GitCommand.REMOTE, emptyList(), silent = true) }.getOrDefault(emptyList())
            .map { it.trim() }.filter { it.isNotEmpty() }

    @Throws(IOException::class)
    fun addRemote(project: Project?, dir: File, name: String, url: String) {
        run(project, dir, GitCommand.REMOTE, listOf("add", name, url))
    }

    /** Pushes [branch] to [remote] and makes it the branch it tracks. */
    @Throws(IOException::class)
    fun push(project: Project?, dir: File, remote: String, url: String, branch: String, auth: GitAuth?) {
        run(project, dir, GitCommand.PUSH, listOf("--set-upstream", remote, "refs/heads/$branch:refs/heads/$branch"), listOf(url), auth)
    }

    @Throws(IOException::class)
    fun status(project: Project?, dir: File): WorkingCopyStatus =
        WorkingCopyStatus.parse(
            run(project, dir, GitCommand.STATUS, listOf("--porcelain=v2", "--branch", "--untracked-files=no"), silent = true),
        )

    @Throws(IOException::class)
    fun fetch(project: Project?, dir: File, urls: List<String>, prune: Boolean, auth: GitAuth?) {
        run(project, dir, GitCommand.FETCH, listOfNotNull("--all", "--prune".takeIf { prune }), urls, auth)
    }

    /** Fast-forwards the current branch; never creates a merge commit behind the user's back. */
    @Throws(IOException::class)
    fun pull(project: Project?, dir: File, urls: List<String>, auth: GitAuth?) {
        run(project, dir, GitCommand.PULL, listOf("--ff-only"), urls, auth)
    }

    @Throws(IOException::class)
    fun checkout(project: Project?, dir: File, branch: String) {
        run(project, dir, GitCommand.CHECKOUT, listOf(branch))
    }

    /** True when [branch] exists locally or on `origin` (as last fetched). */
    fun hasBranch(project: Project?, dir: File, branch: String): Boolean =
        succeeds(project, dir, GitCommand.REV_PARSE, "--verify", "--quiet", "refs/heads/$branch") ||
            succeeds(project, dir, GitCommand.REV_PARSE, "--verify", "--quiet", "refs/remotes/origin/$branch")

    /** The default branch of `origin` as recorded at clone time, else the first usual name that exists. */
    fun defaultBranch(project: Project?, dir: File): String? =
        runCatching { run(project, dir, GitCommand.REV_PARSE, listOf("--abbrev-ref", "origin/HEAD"), silent = true) }.getOrNull()
            ?.firstOrNull()?.trim()?.removePrefix("origin/")?.takeIf { it.isNotEmpty() && it != "HEAD" }
            ?: listOf("main", "master", "develop", "trunk").firstOrNull { hasBranch(project, dir, it) }
}

/** How one repository of a bulk operation ended. */
sealed class Outcome(val text: String) {
    class Done(text: String) : Outcome(text)
    class Skipped(text: String) : Outcome(text)
    class Failed(text: String) : Outcome(text)
}

/** Where one repository of a bulk operation stands. */
sealed class JobState {
    data object Queued : JobState()
    class Running(val text: String) : JobState()
    class Finished(val outcome: Outcome) : JobState()
}

class BulkSummary(val done: Int, val skipped: Int, val failed: Int, val cancelled: Boolean)

/** Lets the caller stop a bulk operation: running git processes are killed, queued repositories skipped. */
class BulkHandle {
    @Volatile
    internal var indicator: ProgressIndicator? = null

    @Volatile
    var cancelled: Boolean = false
        private set

    fun cancel() {
        cancelled = true
        indicator?.cancel()
    }
}

/** Runs the same operation over many repositories, a few at a time, under one cancellable progress. */
object BulkRunner {
    /**
     * [work] runs on pooled threads, [parallelism] at a time, and reports its steps through its second
     * argument. [onState] is called from those threads; [onFinished] on the UI thread.
     */
    fun <T> run(
        project: Project?,
        title: String,
        items: List<T>,
        parallelism: Int,
        work: (T, (String) -> Unit) -> Outcome,
        onState: (T, JobState) -> Unit,
        onFinished: (BulkSummary) -> Unit,
    ): BulkHandle {
        val handle = BulkHandle()
        if (items.isEmpty()) return handle
        items.forEach { onState(it, JobState.Queued) }
        val done = AtomicInteger()
        val skipped = AtomicInteger()
        val failed = AtomicInteger()
        ProgressManager.getInstance().run(object : Task.Backgroundable(project?.takeUnless { it.isDefault }, title, true) {
            private var cancelled = false

            override fun run(indicator: ProgressIndicator) {
                handle.indicator = indicator
                if (handle.cancelled) indicator.cancel()
                indicator.isIndeterminate = false
                indicator.fraction = 0.0
                val finished = AtomicInteger()
                val pool = AppExecutorUtil.createBoundedApplicationPoolExecutor("GitOps Studio bulk git", parallelism.coerceIn(1, 16))
                val futures = items.map { item ->
                    pool.submit {
                        val outcome = when {
                            indicator.isCanceled -> Outcome.Skipped("cancelled")
                            else -> try {
                                onState(item, JobState.Running(""))
                                // A wrapper of its own, so cancelling the task stops every running git process.
                                ProgressManager.getInstance().runProcess(
                                    Computable { work(item) { step -> onState(item, JobState.Running(step)) } },
                                    ProgressWrapper.wrap(indicator),
                                )
                            } catch (_: ProcessCanceledException) {
                                Outcome.Skipped("cancelled")
                            } catch (e: Throwable) {
                                Outcome.Failed(e.userMessage())
                            }
                        }
                        when (outcome) {
                            is Outcome.Done -> done.incrementAndGet()
                            is Outcome.Skipped -> skipped.incrementAndGet()
                            is Outcome.Failed -> failed.incrementAndGet()
                        }
                        onState(item, JobState.Finished(outcome))
                        val count = finished.incrementAndGet()
                        indicator.fraction = count.toDouble() / items.size
                        indicator.text2 = "$count of ${items.size}"
                    }
                }
                futures.forEach { runCatching { it.get() } }
                cancelled = indicator.isCanceled
            }

            override fun onFinished() {
                ApplicationManager.getApplication().invokeLater(
                    { onFinished(BulkSummary(done.get(), skipped.get(), failed.get(), cancelled)) },
                    ModalityState.any(),
                )
            }
        })
        return handle
    }
}
