package io.github.purgator.gitops.ui.toolwindow

import com.intellij.openapi.options.ShowSettingsUtil
import com.intellij.openapi.project.Project
import com.intellij.ui.ScrollPaneFactory
import com.intellij.ui.dsl.builder.panel
import com.intellij.util.ui.JBUI
import io.github.purgator.gitops.core.RepoContext
import io.github.purgator.gitops.core.modules.ModuleRegistry
import io.github.purgator.gitops.core.accounts.Account
import io.github.purgator.gitops.core.util.runWithProgress
import io.github.purgator.gitops.git.BulkGit
import io.github.purgator.gitops.git.RepositoryPublisher
import io.github.purgator.gitops.ui.GitOpsIcons
import io.github.purgator.gitops.ui.GitOpsListener
import io.github.purgator.gitops.ui.repos.PublishRepositoryDialog
import io.github.purgator.gitops.ui.repos.RepositoryBrowser
import io.github.purgator.gitops.ui.settings.GitOpsConfigurable
import io.github.purgator.gitops.ui.setup.SetupWizard
import java.awt.BorderLayout
import java.io.File
import javax.swing.JPanel

/** Shown instead of empty lists while nothing is connected: says exactly what is missing and offers the fix. */
class WelcomePanel(private val project: Project) : JPanel(BorderLayout()) {
    init {
        val context = RepoContext.get(project)
        val registry = ModuleRegistry.get()
        val pending = context.targets().filter { it.account == null }
        val unknown = context.unknownRemotes()
        val bare = context.withoutRemote()
        val accounts = PublishRepositoryDialog.accounts()

        val content = panel {
            row {
                icon(GitOpsIcons.Logo)
                label("GitOps Studio").bold()
            }
            row { comment("Pull requests, pipelines and work items of your cloud repositories, without leaving the IDE.") }
            separator()
            when {
                !context.hasGitRepository() -> {
                    row { label("This project is not a git repository yet.") }
                    val dir = projectDirectory()
                    if (dir != null) {
                        row {
                            button("Create Git Repository") { createRepository(dir) }
                            if (accounts.isNotEmpty()) {
                                button("Create and Publish…") { PublishRepositoryDialog(project, dir, accounts).show() }
                            }
                        }
                        row {
                            comment(
                                "Runs <code>git init</code> in ${dir.path}." +
                                    if (accounts.isNotEmpty()) " Publishing also creates the repository on ${hosts(accounts)} and pushes." else "",
                            )
                        }
                    }
                    if (accounts.isEmpty()) {
                        row { link("Connect an account to publish it") { SetupWizard.show(project) } }
                    }
                }
                pending.isNotEmpty() -> {
                    for (repo in pending) {
                        row {
                            icon(GitOpsIcons.provider(repo.provider.id))
                            label("${repo.ref.fullName} is hosted on ${repo.provider.displayName}, but no account is connected.")
                        }
                    }
                    row { button("Connect an Account…") { SetupWizard.show(project) } }
                }
                unknown.isNotEmpty() -> {
                    for (remote in unknown) {
                        val bean = remote.suggestedModule?.let { registry.bean(it) }
                        row {
                            if (bean != null) {
                                label("${remote.host} looks like ${bean.name}. Enable the ${bean.name} module to work with it.")
                            } else {
                                label("${remote.host} is not recognised. If it is a self-hosted server, connect an account with its URL.")
                            }
                        }
                    }
                    row { button("Set Up…") { SetupWizard.show(project) } }
                }
                bare.isNotEmpty() -> {
                    for (repo in bare) {
                        val dir = File(repo.root.path)
                        row { label("${dir.name} has no remote yet.") }
                        row {
                            if (accounts.isNotEmpty()) {
                                button("Publish…") { PublishRepositoryDialog(project, dir, accounts).show() }
                                    .comment("Creates its repository on ${hosts(accounts)}, makes it the remote and pushes.")
                            } else {
                                button("Connect an Account…") { SetupWizard.show(project) }
                                    .comment("With an account connected, the repository can be created on the hosting service from here.")
                            }
                        }
                    }
                }
                else -> {
                    row { label("No cloud module is enabled yet.") }
                    row { button("Set Up…") { SetupWizard.show(project) } }
                }
            }
            row {
                button("Browse and Clone Repositories…") { RepositoryBrowser.open(project) }
                    .comment("Every repository of a connected account: clone, fetch, pull or check out many at once.")
            }
            row {
                link("Open settings") { ShowSettingsUtil.getInstance().showSettingsDialog(project, GitOpsConfigurable::class.java) }
            }
        }
        content.border = JBUI.Borders.empty(16, 20)
        add(ScrollPaneFactory.createScrollPane(content, true), BorderLayout.CENTER)
    }

    private fun projectDirectory(): File? =
        project.takeUnless { it.isDefault }?.basePath?.let(::File)?.takeIf { it.isDirectory }

    private fun hosts(accounts: List<Account>): String =
        accounts.singleOrNull()?.displayName ?: "the account you pick"

    private fun createRepository(dir: File) {
        project.runWithProgress("Creating the git repository", {
            if (!BulkGit.isRepository(dir)) BulkGit.init(project, dir)
            RepositoryPublisher.register(project, dir)
        }) {
            project.messageBus.syncPublisher(GitOpsListener.TOPIC).targetChanged()
        }
    }
}
