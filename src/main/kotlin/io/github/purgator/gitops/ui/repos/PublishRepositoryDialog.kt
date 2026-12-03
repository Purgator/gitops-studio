package io.github.purgator.gitops.ui.repos

import com.intellij.ide.BrowserUtil
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.components.service
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.ComboBox
import com.intellij.openapi.ui.DialogWrapper
import com.intellij.openapi.ui.ValidationInfo
import com.intellij.ui.SimpleListCellRenderer
import com.intellij.ui.components.JBCheckBox
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBTextField
import com.intellij.ui.dsl.builder.AlignX
import com.intellij.ui.dsl.builder.Row
import com.intellij.ui.dsl.builder.panel
import com.intellij.util.ui.JBUI
import io.github.purgator.gitops.core.ClientCache
import io.github.purgator.gitops.core.accounts.Account
import io.github.purgator.gitops.core.accounts.AccountStore
import io.github.purgator.gitops.core.accounts.CredentialService
import io.github.purgator.gitops.core.model.NewRepository
import io.github.purgator.gitops.core.modules.ModuleRegistry
import io.github.purgator.gitops.core.provider.Capability
import io.github.purgator.gitops.core.provider.HostingProvider
import io.github.purgator.gitops.core.settings.GitOpsSettings
import io.github.purgator.gitops.core.util.Notify
import io.github.purgator.gitops.core.util.runAsync
import io.github.purgator.gitops.core.util.userMessage
import io.github.purgator.gitops.git.BulkGit
import io.github.purgator.gitops.git.GitAuth
import io.github.purgator.gitops.git.Published
import io.github.purgator.gitops.git.RepositoryPublisher
import io.github.purgator.gitops.ui.GitOpsIcons
import io.github.purgator.gitops.ui.GitOpsListener
import java.awt.Dimension
import java.io.File
import javax.swing.DefaultComboBoxModel
import javax.swing.JComponent

/**
 * Creates the repository of a local directory on a hosting service, makes it `origin` and pushes.
 * The directory is turned into a git repository first when it is not one yet.
 */
class PublishRepositoryDialog(private val project: Project, private val dir: File, accounts: List<Account>) : DialogWrapper(project) {
    private val settings = GitOpsSettings.get().values
    private val account = ComboBox(DefaultComboBoxModel(accounts.toTypedArray()))
    private val owner = ComboBox<String>()
    private val ownerLabel = JBLabel("Owner:")
    private val nameField = JBTextField(dir.name)
    private val description = JBTextField()
    private val privateBox = JBCheckBox("Private", true)
    private val ssh = JBCheckBox("Use SSH for the remote", settings.cloneWithSsh)
    private val push = JBCheckBox("Push the current branch", true)
    private val hint = JBLabel(" ")
    private var descriptionRow: Row? = null
    private var visibilityRow: Row? = null
    private var loadSequence = 0
    private var loaded = false
    private var busy = false

    private val chosen: Account? get() = account.selectedItem as? Account
    private val provider: HostingProvider? get() = chosen?.let { ModuleRegistry.get().provider(it.providerId) }

    init {
        title = "Publish ${dir.name}"
        setOKButtonText("Create")
        accounts.firstOrNull { it.id == settings.workspaceAccountId }?.let { account.selectedItem = it }
        account.renderer = SimpleListCellRenderer.create { label, value, _ ->
            label.icon = value?.let { GitOpsIcons.provider(it.providerId) }
            label.text = value?.displayName.orEmpty()
        }
        push.toolTipText = "Nothing is pushed while the repository has no commit"
        account.addActionListener { accountChanged() }
        init()
        accountChanged()
    }

    override fun getPreferredFocusedComponent(): JComponent = nameField

    override fun createCenterPanel(): JComponent = panel {
        row("Account:") { cell(account).align(AlignX.FILL) }
        row(ownerLabel) { cell(owner).align(AlignX.FILL) }
        row("Name:") { cell(nameField).align(AlignX.FILL) }
        descriptionRow = row("Description:") { cell(description).align(AlignX.FILL) }
        visibilityRow = row("") { cell(privateBox) }
        row("") { cell(ssh) }
        row("") { cell(push) }
        row { cell(hint) }
        row {
            comment(
                if (BulkGit.isRepository(dir)) "The new repository becomes the remote <b>origin</b> of ${dir.path}."
                else "${dir.path} becomes a git repository, with the new one as its remote <b>origin</b>.",
            )
        }
    }.apply {
        preferredSize = Dimension(JBUI.scale(460), preferredSize.height)
        applyProvider()
    }

    private fun applyProvider() {
        val provider = provider ?: return
        ownerLabel.text = provider.terms.owner + ":"
        descriptionRow?.visible(provider.repositoryHasDescription)
        visibilityRow?.visible(provider.repositoryHasVisibility)
    }

    private fun accountChanged() {
        val chosen = chosen ?: return
        val provider = provider ?: return
        applyProvider()
        owner.model = DefaultComboBoxModel()
        loaded = false
        isOKActionEnabled = false
        hint.text = "Loading the ${provider.terms.owners.lowercase()}…"
        val sequence = ++loadSequence
        runAsync(
            contentPanel,
            { service<ClientCache>().client(chosen, provider).listOwners() },
            onError = { if (sequence == loadSequence) hint.text = it.userMessage() },
            isAlive = { !isDisposed },
        ) { found ->
            if (sequence != loadSequence) return@runAsync
            owner.model = DefaultComboBoxModel(found.toTypedArray())
            loaded = found.isNotEmpty()
            hint.text = if (found.isEmpty()) "This account has no ${provider.terms.owner.lowercase()} to create a repository in." else " "
            isOKActionEnabled = loaded && !busy
        }
    }

    override fun doValidate(): ValidationInfo? = when {
        nameField.text.isBlank() -> ValidationInfo("Give the repository a name.", nameField)
        else -> null
    }

    override fun doOKAction() {
        val chosen = chosen ?: return
        val provider = provider ?: return
        if (busy || !loaded) return
        val request = NewRepository(
            owner = (owner.selectedItem as? String).orEmpty(),
            name = nameField.text.trim(),
            description = description.text.trim().takeIf { provider.repositoryHasDescription }.orEmpty(),
            private = privateBox.isSelected,
        )
        val useSsh = ssh.isSelected
        val doPush = push.isSelected
        val auth = authFactory(chosen, provider)
        val modality = ModalityState.stateForComponent(contentPanel)
        busy = true
        isOKActionEnabled = false
        setErrorText(null)
        runAsync(
            contentPanel,
            {
                val client = service<ClientCache>().client(chosen, provider)
                val result = RepositoryPublisher.publish(project, dir, client, request, useSsh, doPush, auth) { step ->
                    ApplicationManager.getApplication().invokeLater({ if (!isDisposed) hint.text = step }, modality)
                }
                RepositoryPublisher.register(project, dir)
                result
            },
            onError = {
                busy = false
                isOKActionEnabled = loaded
                hint.text = " "
                setErrorText(it.userMessage())
            },
            isAlive = { !isDisposed },
        ) { done ->
            close(OK_EXIT_CODE)
            report(done)
            if (!project.isDisposed) project.messageBus.syncPublisher(GitOpsListener.TOPIC).targetChanged()
        }
    }

    private fun report(done: Published) {
        val open = "Open in Browser" to { BrowserUtil.browse(done.repository.webUrl) }
        val name = done.repository.fullName
        when {
            done.pushError != null ->
                Notify.warn(project, "Repository created, push failed", "$name is the origin of ${dir.name}, but the push failed: ${done.pushError}", open)
            done.pushedBranch != null ->
                Notify.info(project, "Repository created", "$name is the origin of ${dir.name}; ${done.pushedBranch} was pushed.", open)
            else ->
                Notify.info(project, "Repository created", "$name is the origin of ${dir.name}. Commit, then push to fill it.", open)
        }
    }

    /** Same rule as the repository browser: git gets the account's credential only when the user asked for it. */
    private fun authFactory(chosen: Account, provider: HostingProvider): (String) -> GitAuth? {
        if (!settings.gitUsesAccountCredential) return { null }
        val header = lazy { runCatching { provider.gitAuthorization(service<CredentialService>().source(chosen, provider).get()) }.getOrNull() }
        return { url -> header.value?.let { value -> GitAuth.scope(url, chosen.serverUrl)?.let { GitAuth(it, value) } } }
    }

    companion object {
        /** Accounts of the enabled modules that can create a repository. */
        fun accounts(): List<Account> = ModuleRegistry.get().providers()
            .filter { it.supports(Capability.REPOSITORIES) }
            .flatMap { AccountStore.get().forProvider(it.id) }
    }
}
