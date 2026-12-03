package io.github.purgator.gitops.git

import com.intellij.openapi.project.Project
import com.intellij.openapi.vcs.ProjectLevelVcsManager
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.openapi.vfs.VfsUtil
import com.intellij.vcsUtil.VcsUtil
import git4idea.GitVcs
import git4idea.repo.GitRepositoryManager
import io.github.purgator.gitops.core.model.NewRepository
import io.github.purgator.gitops.core.model.RemoteRepository
import io.github.purgator.gitops.core.provider.HostingClient
import io.github.purgator.gitops.core.util.userMessage
import java.io.File
import java.io.IOException

/** What publishing a directory ended in. The remote repository exists and is `origin` in every case. */
class Published(
    val repository: RemoteRepository,
    val url: String,
    /** The branch that was pushed, if one was. */
    val pushedBranch: String?,
    /** Why the push failed, when it was attempted and did. */
    val pushError: String?,
)

/** Gives a local directory a repository on a hosting service: git init if needed, create, add `origin`, push. */
object RepositoryPublisher {
    const val REMOTE = "origin"

    /**
     * Blocking. Nothing is created on the service when the directory already has an `origin`.
     * A push that fails does not undo the rest: it is reported in the result.
     */
    @Throws(IOException::class)
    fun publish(
        project: Project?,
        dir: File,
        client: HostingClient,
        request: NewRepository,
        ssh: Boolean,
        push: Boolean,
        auth: (String) -> GitAuth? = { null },
        report: (String) -> Unit = {},
    ): Published {
        if (!BulkGit.isRepository(dir)) {
            report("Creating the git repository…")
            BulkGit.init(project, dir)
        }
        if (REMOTE in BulkGit.remotes(project, dir)) throw IOException("${dir.name} already has a remote named $REMOTE.")

        report("Creating ${request.name}…")
        val created = client.createRepository(request)
        val url = if (ssh && created.sshUrl.isNotBlank()) created.sshUrl else created.httpUrl.ifBlank { created.sshUrl }
        try {
            if (url.isBlank()) throw IOException("the service gave no address to push to")
            BulkGit.addRemote(project, dir, REMOTE, url)
        } catch (e: IOException) {
            throw IOException("${created.fullName} was created, but it could not be made the remote of ${dir.name}: ${e.userMessage()}", e)
        }

        val branch = BulkGit.currentBranch(project, dir)
        if (!push || branch == null || !BulkGit.hasCommits(project, dir)) return Published(created, url, null, null)
        report("Pushing $branch…")
        return try {
            BulkGit.push(project, dir, REMOTE, url, branch, auth(url))
            Published(created, url, branch, null)
        } catch (e: IOException) {
            Published(created, url, null, e.userMessage())
        }
    }

    /** Makes the IDE see what git did in [dir]: registers a new repository as a VCS root, refreshes a known one. Blocking. */
    fun register(project: Project, dir: File) {
        if (project.isDefault || project.isDisposed) return
        val root = LocalFileSystem.getInstance().refreshAndFindFileByIoFile(dir) ?: return
        VfsUtil.markDirtyAndRefresh(false, true, false, root)
        val known = GitRepositoryManager.getInstance(project).getRepositoryForRootQuick(root)
        if (known != null) {
            known.update()
            return
        }
        val vcs = ProjectLevelVcsManager.getInstance(project)
        vcs.directoryMappings = VcsUtil.addMapping(vcs.directoryMappings, root.path, GitVcs.NAME)
    }
}
