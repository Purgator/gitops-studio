package io.github.purgator.gitops.ui.repos

import com.intellij.icons.AllIcons
import com.intellij.ide.BrowserUtil
import com.intellij.ide.actions.RevealFileAction
import com.intellij.ide.impl.ProjectUtil
import com.intellij.openapi.actionSystem.ActionManager
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.DefaultActionGroup
import com.intellij.openapi.actionSystem.Separator
import com.intellij.openapi.actionSystem.ToggleAction
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.components.service
import com.intellij.openapi.fileChooser.FileChooserDescriptorFactory
import com.intellij.openapi.project.DumbAware
import com.intellij.openapi.project.Project
import com.intellij.openapi.project.ProjectManager
import com.intellij.openapi.ui.ComboBox
import com.intellij.openapi.ui.DialogWrapper
import com.intellij.openapi.ui.Messages
import com.intellij.openapi.ui.TextFieldWithBrowseButton
import com.intellij.openapi.ui.popup.JBPopupFactory
import com.intellij.openapi.util.text.StringUtil
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.ui.CheckBoxList
import com.intellij.ui.CheckboxTree
import com.intellij.ui.CheckboxTreeBase
import com.intellij.ui.CheckboxTreeListener
import com.intellij.ui.CheckedTreeNode
import com.intellij.ui.DocumentAdapter
import com.intellij.ui.DoubleClickListener
import com.intellij.ui.JBIntSpinner
import com.intellij.ui.PopupHandler
import com.intellij.ui.ScrollPaneFactory
import com.intellij.ui.SearchTextField
import com.intellij.ui.SimpleListCellRenderer
import com.intellij.ui.SimpleTextAttributes
import com.intellij.ui.components.ActionLink
import com.intellij.ui.components.JBCheckBox
import com.intellij.ui.components.JBLabel
import com.intellij.ui.dsl.builder.Align
import com.intellij.ui.dsl.builder.AlignX
import com.intellij.ui.dsl.builder.RightGap
import com.intellij.ui.dsl.builder.panel
import com.intellij.util.Alarm
import com.intellij.util.concurrency.AppExecutorUtil
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.tree.TreeUtil
import io.github.purgator.gitops.core.ClientCache
import io.github.purgator.gitops.core.accounts.Account
import io.github.purgator.gitops.core.accounts.AccountStore
import io.github.purgator.gitops.core.accounts.CredentialService
import io.github.purgator.gitops.core.model.RemoteRepository
import io.github.purgator.gitops.core.modules.ModuleRegistry
import io.github.purgator.gitops.core.provider.Capability
import io.github.purgator.gitops.core.provider.HostingProvider
import io.github.purgator.gitops.core.settings.GitOpsSettings
import io.github.purgator.gitops.core.util.Notify
import io.github.purgator.gitops.core.util.runAsync
import io.github.purgator.gitops.core.util.userMessage
import io.github.purgator.gitops.core.workspace.FolderLayout
import io.github.purgator.gitops.core.workspace.FolderPlanner
import io.github.purgator.gitops.core.workspace.LocalClone
import io.github.purgator.gitops.core.workspace.LocalClones
import io.github.purgator.gitops.core.workspace.RepoQuery
import io.github.purgator.gitops.core.workspace.WorkingCopyStatus
import io.github.purgator.gitops.core.workspace.repositoryKey
import io.github.purgator.gitops.git.BulkGit
import io.github.purgator.gitops.git.BulkHandle
import io.github.purgator.gitops.git.BulkRunner
import io.github.purgator.gitops.git.GitAuth
import io.github.purgator.gitops.git.JobState
import io.github.purgator.gitops.git.Outcome
import io.github.purgator.gitops.ui.GitOpsIcons
import io.github.purgator.gitops.ui.Html
import io.github.purgator.gitops.ui.copyToClipboard
import io.github.purgator.gitops.ui.setup.SetupWizard
import io.github.purgator.gitops.ui.simpleAction
import java.awt.BorderLayout
import java.awt.Dimension
import java.awt.FlowLayout
import java.awt.event.MouseEvent
import java.io.File
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import javax.swing.DefaultComboBoxModel
import javax.swing.Icon
import javax.swing.JButton
import javax.swing.JComponent
import javax.swing.JPanel
import javax.swing.JProgressBar
import javax.swing.JTree
import javax.swing.ToolTipManager
import javax.swing.event.DocumentEvent
import javax.swing.event.TreeExpansionEvent
import javax.swing.event.TreeExpansionListener
import javax.swing.tree.DefaultTreeModel
import javax.swing.tree.TreePath

/** One repository of the account, with what is known of its clone on this machine. */
internal class RepoEntry(val repo: RemoteRepository, val key: String) {
    /** Folders under the workspace directory where the repository is (or would be) cloned. */
    @Volatile
    var folders: List<String> = emptyList()

    @Volatile
    var clone: LocalClone? = null

    @Volatile
    var status: WorkingCopyStatus? = null

    /** Progress or result of the last bulk operation. */
    @Volatile
    var job: JobState? = null

    val branch: String? get() = status?.branch ?: clone?.branch
}

/** [location] is the folder relative to the workspace directory, with `/` between levels. */
private class FolderNode(val name: String, val location: String) : CheckedTreeNode(name)

private class RepoNode(val entry: RepoEntry) : CheckedTreeNode(entry)

private class LayoutChoice(val layout: FolderLayout, val label: String) {
    override fun toString(): String = label
}

/**
 * Every repository of an account in one window: what is cloned and in which state, and the bulk actions
 * (clone, fetch, pull, checkout) on the ones you tick. The tree mirrors the folders of the workspace
 * directory, so what you see is where things are cloned.
 */
class RepositoryBrowser internal constructor(private val project: Project, accounts: List<Account>) :
    DialogWrapper(project, true, IdeModalityType.MODELESS) {

    private val settings = GitOpsSettings.get().values
    private val gitProject: Project? = project.takeUnless { it.isDefault }

    private val account = ComboBox(DefaultComboBoxModel(accounts.toTypedArray()))
    private val search = SearchTextField(false)
    // Filters: what to show, then conditions that all have to hold.
    private val showCloned = JBCheckBox("Cloned", true)
    private val showNotCloned = JBCheckBox("Not cloned", true)
    private val onlyBehind = JBCheckBox("Behind the remote")
    private val onlyChanges = JBCheckBox("Local changes")
    private val onlyOffDefault = JBCheckBox("Not on the default branch")
    private val onlyChecked = JBCheckBox("Checked")
    private val onlyFailed = JBCheckBox("Failed")
    private val filterBoxes get() = listOf(showCloned, showNotCloned, onlyBehind, onlyChanges, onlyOffDefault, onlyChecked, onlyFailed)
    private val ownersButton = JButton()
    private var owners: List<String> = emptyList()
    private val hiddenOwners = HashSet<String>()
    private val directory = TextFieldWithBrowseButton()
    private val layout = ComboBox<LayoutChoice>()
    private val groupSize = JBIntSpinner(settings.workspaceGroupSize.coerceIn(2, 20), 2, 20)
    private val groupDepth = JBIntSpinner(settings.workspaceGroupDepth.coerceIn(1, 4), 1, 4)
    private val summary = JBLabel(" ")
    private val hint = JBLabel(" ")
    private val progress = JProgressBar()
    private val stop = JButton("Stop")

    private val root = CheckedTreeNode(null)
    private val tree = CheckboxTree(Renderer(), root, CheckboxTreeBase.CheckPolicy(true, true, true, true))

    private val alarm = Alarm(Alarm.ThreadToUse.SWING_THREAD, disposable)
    private val scanAlarm = Alarm(Alarm.ThreadToUse.SWING_THREAD, disposable)
    private val repaintPending = AtomicBoolean()
    private val statusPool = AppExecutorUtil.createBoundedApplicationPoolExecutor("GitOps Studio status", 4)

    private var entries: List<RepoEntry> = emptyList()
    private var shown: List<RepoEntry> = emptyList()
    private val checked = HashSet<String>()
    private val collapsed = HashSet<String>()
    private var loadSequence = 0
    private var scanSequence = 0
    private var building = false
    private var running: BulkHandle? = null
    private val toggledNodes = ArrayList<CheckedTreeNode>()
    private var lastSelection: List<TreePath> = emptyList()
    private var previousSelection: List<TreePath> = emptyList()
    private var selectionChangedAt = 0L
    private var runningTotal = 0

    private val provider: HostingProvider?
        get() = (account.selectedItem as? Account)?.let { ModuleRegistry.get().provider(it.providerId) }

    // Declared before the initializer, which builds the toolbar and the context menu from them.
    private val fetchAction by lazy { simpleAction("Fetch", AllIcons.Vcs.Fetch, "Fetch every remote of the cloned repositories", ::anyCloned, showText = true) { fetch() } }
    private val pullAction by lazy { simpleAction("Pull", AllIcons.Actions.CheckOut, "Fast-forward the current branch of the cloned repositories", ::anyCloned, showText = true) { pull() } }
    private val checkoutDefaultAction by lazy { simpleAction(
        "Checkout Default Branch", AllIcons.Vcs.BranchNode,
        "Switch the cloned repositories to their default branch (main, master, …). Repositories with local changes are left alone.",
        ::anyCloned, showText = true,
    ) { checkout(null) } }
    private val checkoutAction by lazy { simpleAction("Checkout Branch…", null, "Switch the cloned repositories that have it to a branch of your choice", ::anyCloned) {
        val branch = Messages.showInputDialog(contentPanel, "Branch to check out where it exists:", "Checkout Branch", null)?.trim()
        if (!branch.isNullOrEmpty()) checkout(branch)
    } }
    private val openAction by lazy { simpleAction("Open as Project", AllIcons.Actions.MenuOpen, enabled = { single()?.clone != null }) { single()?.clone?.let { openProject(it.dir) } } }
    private val browseAction by lazy { simpleAction("Open in Browser", AllIcons.General.Web, enabled = { single() != null }) { single()?.let { BrowserUtil.browse(it.repo.webUrl) } } }
    private val revealAction by lazy { simpleAction("Show in File Manager", enabled = { single()?.clone != null }) { single()?.clone?.let { RevealFileAction.openDirectory(it.dir) } } }
    private val checkSelectedAction by lazy {
        simpleAction("Check Selected Rows", AllIcons.Actions.Checked, "Tick every repository of the selected rows", { tree.selectionCount > 0 }) {
            setChecked(selectedEntries(), true)
        }
    }
    private val uncheckSelectedAction by lazy {
        simpleAction("Uncheck Selected Rows", AllIcons.Actions.Cancel, "Untick every repository of the selected rows", { tree.selectionCount > 0 }) {
            setChecked(selectedEntries(), false)
        }
    }
    private val copyUrlAction by lazy { simpleAction("Copy Clone URL", AllIcons.Actions.Copy, enabled = { single() != null }) { single()?.let { copyToClipboard(cloneUrl(it)) } } }

    init {
        title = "Repositories"
        setOKButtonText("Clone")
        setCancelButtonText("Close")
        isOKActionEnabled = false

        accounts.firstOrNull { it.id == settings.workspaceAccountId }?.let { account.selectedItem = it }
        account.renderer = SimpleListCellRenderer.create { label, value, _ ->
            label.icon = value?.let { GitOpsIcons.provider(it.providerId) }
            label.text = value?.displayName.orEmpty()
        }
        search.textEditor.emptyText.text = "Filter: billing -test acme.*.api"
        search.toolTipText = "Every word must match the name or its ${ownerWord()}. Start a word with - to exclude it; * is a wildcard."
        directory.text = settings.workspaceDirectory.ifBlank { defaultDirectory() }
        directory.addBrowseFolderListener(project, FileChooserDescriptorFactory.createSingleFolderDescriptor().withTitle("Workspace Directory"))
        progress.isVisible = false
        ownersButton.isVisible = false
        ownersButton.addActionListener { chooseOwners() }
        onlyBehind.toolTipText = "Commits to pull, as of the last fetch"
        onlyChanges.toolTipText = "Tracked files modified or staged"
        onlyChecked.toolTipText = "Review what is ticked"
        onlyFailed.toolTipText = "Repositories the last operation failed on"
        stop.isVisible = false
        stop.addActionListener { running?.cancel() }
        hint.foreground = Html.gray
        fillLayouts()

        tree.isRootVisible = false
        tree.showsRootHandles = true
        tree.emptyText.text = "Loading…"
        tree.addCheckboxTreeListener(object : CheckboxTreeListener {
            override fun nodeStateChanged(node: CheckedTreeNode) {
                if (building) return
                // One click reports the box, its folder and its children: handle them as one change.
                toggledNodes += node
                if (toggledNodes.size == 1) onEdt { boxesToggled() }
            }
        })
        tree.addTreeSelectionListener {
            previousSelection = lastSelection
            lastSelection = tree.selectionPaths.orEmpty().toList()
            selectionChangedAt = System.currentTimeMillis()
            updateHint()
            updateSummary()
        }
        tree.addTreeExpansionListener(object : TreeExpansionListener {
            override fun treeExpanded(event: TreeExpansionEvent) = remember(event, false)
            override fun treeCollapsed(event: TreeExpansionEvent) = remember(event, true)

            private fun remember(event: TreeExpansionEvent, isCollapsed: Boolean) {
                val folder = event.path.lastPathComponent as? FolderNode ?: return
                if (building) return
                if (isCollapsed) collapsed += folder.location else collapsed -= folder.location
            }
        })
        object : DoubleClickListener() {
            override fun onDoubleClick(event: MouseEvent): Boolean {
                val entry = (tree.getClosestPathForLocation(event.x, event.y)?.lastPathComponent as? RepoNode)?.entry ?: return false
                entry.clone?.let { openProject(it.dir) } ?: return false
                return true
            }
        }.installOn(tree)
        PopupHandler.installPopupMenu(tree, contextMenu(), "GitOpsStudio.RepositoriesPopup")
        ToolTipManager.sharedInstance().registerComponent(tree)

        account.addActionListener {
            settings.workspaceAccountId = (account.selectedItem as? Account)?.id.orEmpty()
            checked.clear()
            fillLayouts()
            load()
        }
        search.addDocumentListener(object : DocumentAdapter() {
            override fun textChanged(e: DocumentEvent) = later(200) { rebuildTree() }
        })
        filterBoxes.forEach { box -> box.addActionListener { rebuildTree() } }
        layout.addActionListener {
            if (building) return@addActionListener
            settings.workspaceLayout = (layout.selectedItem as? LayoutChoice)?.layout?.name ?: settings.workspaceLayout
            replan()
        }
        groupSize.addChangeListener { settings.workspaceGroupSize = groupSize.number; replan() }
        groupDepth.addChangeListener { settings.workspaceGroupDepth = groupDepth.number; replan() }
        directory.textField.document.addDocumentListener(object : DocumentAdapter() {
            override fun textChanged(e: DocumentEvent) {
                settings.workspaceDirectory = directory.text.trim()
                scanAlarm.cancelAllRequests()
                scanAlarm.addRequest({ scanLocal() }, 600)
            }
        })

        init()
        load()
    }

    private fun later(delay: Int, action: () -> Unit) {
        alarm.cancelAllRequests()
        alarm.addRequest(action, delay)
    }

    private fun ownerWord(): String = (provider?.terms?.owner ?: "Owner").lowercase()

    private fun defaultDirectory(): String {
        val base = gitProject?.basePath?.let { File(it).parent }
        return base ?: File(System.getProperty("user.home"), "source").path
    }

    private fun fillLayouts() {
        building = true
        val owner = ownerWord()
        val choices = listOf(
            LayoutChoice(FolderLayout.OWNER_PREFIX, "By $owner, then by name prefix"),
            LayoutChoice(FolderLayout.OWNER, "By $owner"),
            LayoutChoice(FolderLayout.PREFIX, "By name prefix"),
            LayoutChoice(FolderLayout.FLAT, "All in one folder"),
        )
        layout.model = DefaultComboBoxModel(choices.toTypedArray())
        layout.selectedItem = choices.first { it.layout == FolderLayout.of(settings.workspaceLayout) }
        building = false
    }

    override fun getDimensionServiceKey(): String = "GitOpsStudio.RepositoryBrowser"

    override fun getPreferredFocusedComponent(): JComponent = search.textEditor

    override fun createCenterPanel(): JComponent {
        val toolbar = ActionManager.getInstance().createActionToolbar("GitOpsStudio.Repositories", toolbarActions(), true)
        toolbar.targetComponent = tree
        return panel {
            row {
                cell(account).gap(RightGap.SMALL)
                cell(search).align(AlignX.FILL).resizableColumn().gap(RightGap.SMALL)
                cell(ownersButton)
            }
            row("Show:") {
                cell(showCloned).gap(RightGap.SMALL)
                cell(showNotCloned)
                label("Only:").gap(RightGap.SMALL)
                cell(onlyBehind).gap(RightGap.SMALL)
                cell(onlyChanges).gap(RightGap.SMALL)
                cell(onlyOffDefault).gap(RightGap.SMALL)
                cell(onlyChecked).gap(RightGap.SMALL)
                cell(onlyFailed)
            }
            row { cell(toolbar.component).align(AlignX.FILL) }
            row { cell(ScrollPaneFactory.createScrollPane(tree)).align(Align.FILL) }.resizableRow()
            row { cell(hint).align(AlignX.FILL) }
            row("Directory:") {
                cell(directory).align(AlignX.FILL).resizableColumn()
                    .comment("Repositories are cloned here, and clones already here are recognised wherever they sit.")
            }
            row("Folders:") {
                cell(layout).gap(RightGap.SMALL)
                label("a folder from").gap(RightGap.SMALL)
                cell(groupSize).gap(RightGap.SMALL)
                label("repositories starting alike, up to").gap(RightGap.SMALL)
                cell(groupDepth).gap(RightGap.SMALL)
                label("levels")
            }
            row {
                cell(summary).align(AlignX.FILL).resizableColumn()
                cell(progress).gap(RightGap.SMALL)
                cell(stop)
            }
        }.apply { preferredSize = Dimension(JBUI.scale(900), JBUI.scale(640)) }
    }

    // ------------------------------------------------------------------ loading

    private fun load() {
        val chosen = account.selectedItem as? Account ?: return
        val provider = provider ?: return
        val request = ++loadSequence
        tree.setPaintBusy(true)
        tree.emptyText.text = "Loading…"
        val servers = AccountStore.get().forProvider(provider.id).map { it.serverUrl }
        runAsync(contentPanel, {
            service<ClientCache>().client(chosen, provider).listRepositories("").map { repo ->
                val key = sequenceOf(repo.httpUrl, repo.sshUrl).filter { it.isNotBlank() }
                    .firstNotNullOfOrNull { repositoryKey(provider, servers, it) }
                RepoEntry(repo, key ?: repo.fullName.lowercase())
            }.distinctBy { it.key }
        }, onError = {
            if (request != loadSequence) return@runAsync
            tree.setPaintBusy(false)
            entries = emptyList()
            rebuildTree()
            tree.emptyText.text = it.userMessage()
        }, isAlive = { !isDisposed }) { loaded ->
            if (request != loadSequence) return@runAsync
            tree.setPaintBusy(false)
            tree.emptyText.text = "No repository matches"
            entries = loaded
            checked.retainAll(loaded.map { it.key }.toSet())
            owners = loaded.map { it.repo.owner }.filter { it.isNotEmpty() }.distinct().sortedBy { it.lowercase() }
            hiddenOwners.retainAll(owners.toSet())
            ownersButton.isVisible = owners.size > 1
            updateOwnersButton()
            plan()
            rebuildTree()
            scanLocal()
        }
    }

    private fun plan() {
        val items = entries.map { FolderPlanner.Item(it.key, it.repo.owner, it.repo.name) }
        val chosen = (layout.selectedItem as? LayoutChoice)?.layout ?: FolderLayout.OWNER_PREFIX
        val folders = FolderPlanner.plan(items, chosen, groupSize.number, groupDepth.number)
        entries.forEach { it.folders = folders[it.key].orEmpty() }
    }

    private fun replan() {
        plan()
        rebuildTree()
    }

    private fun workspace(): File? = directory.text.trim().takeIf { it.isNotEmpty() }?.let(::File)

    private fun target(entry: RepoEntry, base: File): File =
        (entry.folders + FolderPlanner.sanitize(entry.repo.name)).fold(base) { dir, name -> File(dir, name) }

    /** Looks for existing clones in the workspace directory, then asks git how each one stands. */
    private fun scanLocal() {
        if (running != null) return
        val provider = provider ?: return
        val base = workspace()
        val request = ++scanSequence
        val servers = AccountStore.get().forProvider(provider.id).map { it.serverUrl }
        val known = entries
        runAsync(contentPanel, {
            val byKey = HashMap<String, LocalClone>()
            if (base != null && base.isDirectory) {
                for (clone in LocalClones.scan(base) { request != scanSequence }) {
                    clone.remoteUrls.firstNotNullOfOrNull { repositoryKey(provider, servers, it) }?.let { byKey.putIfAbsent(it, clone) }
                }
            }
            byKey
        }, isAlive = { !isDisposed }) { byKey ->
            if (request != scanSequence || running != null) return@runAsync
            known.forEach {
                it.clone = byKey[it.key]
                it.status = null
            }
            rebuildTree()
            val cloned = known.filter { it.clone != null }
            val left = AtomicInteger(cloned.size)
            for (entry in cloned) {
                statusPool.execute {
                    if (request == scanSequence && !isDisposed) refreshStatus(entry)
                    repaintSoon()
                    if (left.decrementAndGet() == 0) onEdt { if (request == scanSequence && (onlyBehind.isSelected || onlyChanges.isSelected || onlyOffDefault.isSelected)) rebuildTree() }
                }
            }
        }
    }

    private fun refreshStatus(entry: RepoEntry) {
        val dir = entry.clone?.dir ?: return
        entry.status = runCatching { BulkGit.status(gitProject, dir) }.getOrNull()
    }

    private fun onEdt(action: () -> Unit) =
        ApplicationManager.getApplication().invokeLater({ if (!isDisposed) action() }, ModalityState.any())

    /** Row texts change from background threads; coalesce the repaints. */
    private fun repaintSoon() {
        if (!repaintPending.compareAndSet(false, true)) return
        AppExecutorUtil.getAppScheduledExecutorService().schedule({
            onEdt {
                repaintPending.set(false)
                TreeUtil.invalidateCacheAndRepaint(tree.ui)
                updateSummary()
            }
        }, 120, TimeUnit.MILLISECONDS)
    }

    // ------------------------------------------------------------------ tree

    private fun offDefault(entry: RepoEntry): Boolean =
        entry.clone != null && entry.repo.defaultBranch.isNotEmpty() && entry.branch != entry.repo.defaultBranch

    private fun matches(entry: RepoEntry, query: RepoQuery): Boolean {
        if (entry.repo.owner in hiddenOwners) return false
        if (!query.isEmpty && !query.matches(entry.repo.fullName)) return false
        if (!(if (entry.clone != null) showCloned else showNotCloned).isSelected) return false
        val status = entry.status
        return (!onlyBehind.isSelected || (status?.behind ?: 0) > 0) &&
            (!onlyChanges.isSelected || status?.dirty == true) &&
            (!onlyOffDefault.isSelected || offDefault(entry)) &&
            (!onlyChecked.isSelected || entry.key in checked) &&
            (!onlyFailed.isSelected || (entry.job as? JobState.Finished)?.outcome is Outcome.Failed)
    }

    private fun filtering(): Boolean =
        hiddenOwners.isNotEmpty() || !showCloned.isSelected || !showNotCloned.isSelected ||
            listOf(onlyBehind, onlyChanges, onlyOffDefault, onlyChecked, onlyFailed).any { it.isSelected }

    private fun updateOwnersButton() {
        val word = provider?.terms?.owners ?: "Owners"
        val visible = owners.size - hiddenOwners.size
        ownersButton.text = if (hiddenOwners.isEmpty()) "$word: all" else "$word: $visible of ${owners.size}"
    }

    /** A list of check boxes under the button, one per project (owner, group, …). */
    private fun chooseOwners() {
        val list = CheckBoxList<String>()
        owners.forEach { list.addItem(it, it, it !in hiddenOwners) }
        fun changed() {
            updateOwnersButton()
            rebuildTree()
        }
        list.setCheckBoxListListener { index, selected ->
            val owner = list.getItemAt(index) ?: return@setCheckBoxListListener
            if (selected) hiddenOwners -= owner else hiddenOwners += owner
            changed()
        }
        fun setAll(selected: Boolean) {
            hiddenOwners.clear()
            if (!selected) hiddenOwners += owners
            owners.forEach { list.setItemSelected(it, selected) }
            list.repaint()
            changed()
        }
        val links = JPanel(FlowLayout(FlowLayout.LEFT, JBUI.scale(10), JBUI.scale(4))).apply {
            add(ActionLink("All") { setAll(true) })
            add(ActionLink("None") { setAll(false) })
        }
        val content = JPanel(BorderLayout()).apply {
            add(links, BorderLayout.NORTH)
            add(ScrollPaneFactory.createScrollPane(list, true), BorderLayout.CENTER)
            preferredSize = Dimension(JBUI.scale(300), JBUI.scale(360))
        }
        JBPopupFactory.getInstance().createComponentPopupBuilder(content, list)
            .setRequestFocus(true).setResizable(true).setMovable(false)
            .createPopup().showUnderneathOf(ownersButton)
    }

    private fun rebuildTree() {
        val query = RepoQuery(search.text)
        shown = entries.filter { matches(it, query) }

        building = true
        root.removeAllChildren()
        val folders = HashMap<String, FolderNode>()
        for (entry in shown.sortedBy { it.repo.name.lowercase() }) {
            var parent: CheckedTreeNode = root
            var path = ""
            for (name in entry.folders) {
                path = if (path.isEmpty()) name else "$path/$name"
                parent = folders.getOrPut(path.lowercase()) { FolderNode(name, path).also { node -> insertFolder(parent, node) } }
            }
            parent.add(RepoNode(entry))
        }
        applyChecks()
        (tree.model as DefaultTreeModel).reload()
        // A filter is a search: show what it found. Otherwise keep the folders as the user left them.
        val expandAll = !query.isEmpty || filtering()
        folders.values.forEach { node ->
            val hidden = collapsed.any { node.location == it || node.location.startsWith("$it/") }
            if (expandAll || !hidden) tree.expandPath(TreePath(node.path))
        }
        building = false
        updateSummary()
        updateHint()
    }

    /** Folders stay before repositories, in alphabetical order. */
    private fun insertFolder(parent: CheckedTreeNode, node: FolderNode) {
        val index = (0 until parent.childCount).firstOrNull { i ->
            val sibling = parent.getChildAt(i)
            sibling !is FolderNode || sibling.name.lowercase() > node.name.lowercase()
        } ?: parent.childCount
        parent.insert(node, index)
    }

    private fun repoNodes(from: CheckedTreeNode = root): Sequence<RepoNode> = sequence {
        for (i in 0 until from.childCount) {
            when (val child = from.getChildAt(i)) {
                is RepoNode -> yield(child)
                is CheckedTreeNode -> yieldAll(repoNodes(child))
            }
        }
    }

    /** Pushes [checked] to the nodes; a folder is ticked when everything in it is. */
    private fun applyChecks() {
        fun apply(node: CheckedTreeNode): Boolean {
            if (node is RepoNode) {
                node.isChecked = node.entry.key in checked
                return node.isChecked
            }
            var all = node.childCount > 0
            for (i in 0 until node.childCount) all = apply(node.getChildAt(i) as CheckedTreeNode) && all
            node.isChecked = all
            return all
        }
        apply(root)
    }

    private fun syncChecks() {
        for (node in repoNodes()) if (node.isChecked) checked += node.entry.key else checked -= node.entry.key
    }

    private fun entriesUnder(node: Any?): List<RepoEntry> = when (node) {
        is RepoNode -> listOf(node.entry)
        is CheckedTreeNode -> repoNodes(node).map { it.entry }.toList()
        else -> emptyList()
    }

    /**
     * A box changed, by a click or the space bar. When its row is one of several selected rows, they all
     * follow it: selecting a range and ticking one box ticks the range. A click on a box narrows the
     * selection to that row just before, hence the look at the selection it replaced.
     */
    private fun boxesToggled() {
        val toggled = toggledNodes.toList()
        toggledNodes.clear()
        syncChecks()
        val current = tree.selectionPaths.orEmpty().toList()
        val recent = previousSelection.takeIf { System.currentTimeMillis() - selectionChangedAt < 800 }.orEmpty()
        val group = listOf(current, recent).firstOrNull { paths -> paths.size > 1 && paths.any { it.lastPathComponent in toggled } }
        if (group != null) {
            val origin = toggled.first { node -> group.any { it.lastPathComponent === node } }
            setChecked(group.flatMap { entriesUnder(it.lastPathComponent) }, origin.isChecked)
            tree.selectionPaths = group.toTypedArray()
        }
        updateSummary()
    }

    private fun setChecked(items: Collection<RepoEntry>, state: Boolean) {
        items.forEach { if (state) checked += it.key else checked -= it.key }
        building = true
        applyChecks()
        building = false
        tree.repaint()
        updateSummary()
        if (onlyChecked.isSelected) rebuildTree()
    }

    private fun check(select: (RepoEntry) -> Boolean) {
        shown.forEach { if (select(it)) checked += it.key else checked -= it.key }
        applyChecks()
        tree.repaint()
        updateSummary()
    }

    private fun selectedEntries(): List<RepoEntry> =
        tree.selectionPaths.orEmpty().flatMap { path ->
            when (val node = path.lastPathComponent) {
                is RepoNode -> listOf(node.entry)
                is CheckedTreeNode -> repoNodes(node).map { it.entry }.toList()
                else -> emptyList()
            }
        }.distinct()

    /** What the actions work on: the ticked repositories, else the highlighted rows, else everything shown. */
    private fun targets(): List<RepoEntry> {
        val ticked = entries.filter { it.key in checked }
        if (ticked.isNotEmpty()) return ticked
        return selectedEntries().ifEmpty { shown }
    }

    private fun scope(): String {
        val ticked = entries.count { it.key in checked }
        val selected = selectedEntries().size
        return when {
            ticked > 0 -> "$ticked checked"
            selected > 0 -> "$selected selected"
            else -> "all ${shown.size} shown"
        }
    }

    /** Size on the server of [repos], such as `1.2 GB`; null when the service gives no size. */
    private fun sizeOf(repos: Collection<RepoEntry>): String? {
        val known = repos.filter { it.repo.sizeKb > 0 }
        if (known.isEmpty()) return null
        val unknown = repos.size - known.size
        return StringUtil.formatFileSize(known.sumOf { it.repo.sizeKb } * 1024) + if (unknown > 0) " + $unknown of unknown size" else ""
    }

    private fun updateSummary() {
        val cloning = entries.filter { it.key in checked && it.clone == null }
        val toClone = cloning.size
        val weight = sizeOf(cloning)
        setOKButtonText(
            if (toClone == 0) "Clone"
            else "Clone $toClone " + (if (toClone == 1) "Repository" else "Repositories") + (weight?.let { " ($it)" } ?: ""),
        )
        isOKActionEnabled = toClone > 0 && running == null
        val parts = mutableListOf("${entries.size} repositories" + (sizeOf(entries)?.let { " ($it)" } ?: ""))
        if (shown.size != entries.size) parts += "${shown.size} shown"
        parts += "${entries.count { it.clone != null }} cloned"
        if (toClone > 0) parts += "to clone: $toClone" + (weight?.let { ", $it" } ?: "")
        parts += "actions apply to ${scope()}"
        summary.text = parts.joinToString("  ·  ")
        val handle = running
        progress.isVisible = handle != null
        stop.isVisible = handle != null
        stop.isEnabled = handle?.cancelled == false
        if (handle != null) {
            progress.maximum = runningTotal
            progress.value = entries.count { it.job is JobState.Finished }
        }
    }

    private fun updateHint() {
        val base = workspace()
        val node = tree.selectionPath?.lastPathComponent
        val selected = if (tree.selectionCount > 1) selectedEntries() else emptyList()
        hint.text = when {
            selected.size > 1 -> "${selected.size} repositories selected" + (sizeOf(selected)?.let { " ($it)" } ?: "") +
                ". Space, or a click on the box of one of them, checks or unchecks them all."
            node is RepoNode && node.entry.clone != null -> node.entry.clone!!.dir.path
            node is RepoNode && base != null -> "Will be cloned into ${target(node.entry, base).path}"
            node is FolderNode && base != null -> File(base, node.location).path
            else -> " "
        }
    }

    private inner class Renderer : CheckboxTree.CheckboxTreeCellRenderer() {
        override fun customizeRenderer(tree: JTree, value: Any, selected: Boolean, expanded: Boolean, leaf: Boolean, row: Int, hasFocus: Boolean) {
            val text = textRenderer
            when (value) {
                is FolderNode -> {
                    toolTipText = null
                    text.icon = AllIcons.Nodes.Folder
                    text.append(value.name)
                    val repos = repoNodes(value).toList()
                    val cloned = repos.count { it.entry.clone != null }
                    val details = listOfNotNull(repos.size.toString(), "$cloned cloned".takeIf { cloned > 0 }, sizeOf(repos.map { it.entry }))
                    text.append("  " + details.joinToString(", "), SimpleTextAttributes.GRAYED_SMALL_ATTRIBUTES)
                }
                is RepoNode -> render(value.entry)
            }
        }

        private fun colored(color: java.awt.Color) = SimpleTextAttributes(SimpleTextAttributes.STYLE_PLAIN, color)

        private fun render(entry: RepoEntry) {
            val text = textRenderer
            val clone = entry.clone
            val repo = entry.repo
            text.icon = if (clone != null) AllIcons.Vcs.Branch else AllIcons.Vcs.Clone
            text.append(repo.name, if (clone != null) SimpleTextAttributes.REGULAR_ATTRIBUTES else SimpleTextAttributes.GRAYED_ATTRIBUTES)
            if (repo.archived) text.append("  archived", SimpleTextAttributes.GRAYED_SMALL_ATTRIBUTES)
            if (repo.fork) text.append("  fork", SimpleTextAttributes.GRAYED_SMALL_ATTRIBUTES)
            if (clone != null) {
                val status = entry.status
                val offDefault = repo.defaultBranch.isNotEmpty() && entry.branch != null && entry.branch != repo.defaultBranch
                text.append("  " + (entry.branch ?: "detached"), if (offDefault) colored(Html.purple) else SimpleTextAttributes.GRAYED_ATTRIBUTES)
                if (status != null) {
                    if (status.ahead > 0) text.append(" ↑${status.ahead}", colored(Html.green))
                    if (status.behind > 0) text.append(" ↓${status.behind}", colored(Html.orange))
                    if (status.dirty) text.append("  modified", colored(Html.orange))
                }
                val expected = workspace()?.let { target(entry, it) }
                if (expected != null && expected != clone.dir) {
                    val shownPath = workspace()?.let { clone.dir.relativeToOrNull(it)?.path }?.takeUnless { it.startsWith("..") } ?: clone.dir.path
                    text.append("  in $shownPath", SimpleTextAttributes.GRAYED_SMALL_ATTRIBUTES)
                }
            } else if (repo.sizeKb > 0) {
                text.append("  " + StringUtil.formatFileSize(repo.sizeKb * 1024), SimpleTextAttributes.GRAYED_SMALL_ATTRIBUTES)
            }
            when (val job = entry.job) {
                null -> Unit
                is JobState.Queued -> text.append("   queued", SimpleTextAttributes.GRAYED_ITALIC_ATTRIBUTES)
                is JobState.Running -> text.append("   " + job.text.ifBlank { "working" } + "…", SimpleTextAttributes.GRAYED_ITALIC_ATTRIBUTES)
                is JobState.Finished -> when (val outcome = job.outcome) {
                    is Outcome.Done -> text.append("   ✔ ${outcome.text}", colored(Html.green))
                    is Outcome.Skipped -> text.append("   – ${outcome.text}", colored(Html.orange))
                    is Outcome.Failed -> text.append("   ✖ ${outcome.text}", colored(Html.red))
                }
            }
            toolTipText = listOf(repo.fullName, repo.description.lineSequence().firstOrNull().orEmpty(), clone?.dir?.path.orEmpty())
                .filter { it.isNotBlank() }.joinToString("<br>") { Html.esc(it) }.let { "<html>$it</html>" }
        }
    }

    // ------------------------------------------------------------------ actions

    private fun toggle(text: String, description: String, get: () -> Boolean, set: (Boolean) -> Unit): AnAction =
        object : ToggleAction(text, description, null), DumbAware {
            override fun getActionUpdateThread(): ActionUpdateThread = ActionUpdateThread.EDT
            override fun isSelected(e: AnActionEvent): Boolean = get()
            override fun setSelected(e: AnActionEvent, state: Boolean) = set(state)
        }

    private fun popup(text: String, icon: Icon, vararg actions: AnAction): DefaultActionGroup =
        DefaultActionGroup(text, actions.toList()).apply {
            isPopup = true
            templatePresentation.icon = icon
        }

    private fun idle(): Boolean = running == null

    private fun anyCloned(): Boolean = idle() && targets().any { it.clone != null }

    private fun single(): RepoEntry? = selectedEntries().singleOrNull()

    private fun toolbarActions(): DefaultActionGroup = DefaultActionGroup(
        simpleAction("Refresh", AllIcons.Actions.Refresh, "Reload the repositories and look for clones again", ::idle) { load() },
        Separator.getInstance(),
        simpleAction("Check All Shown", AllIcons.Actions.Selectall) { check { true } },
        checkSelectedAction,
        uncheckSelectedAction,
        simpleAction("Uncheck All", AllIcons.Actions.Unselectall) {
            checked.clear()
            check { false }
        },
        popup(
            "Check…", AllIcons.Actions.ListFiles,
            simpleAction("Not Cloned") { check { it.clone == null } },
            simpleAction("Cloned") { check { it.clone != null } },
            simpleAction("Behind the Remote") { check { (it.status?.behind ?: 0) > 0 } },
            simpleAction("Not on the Default Branch") { check(::offDefault) },
            checkSelectedAction,
            uncheckSelectedAction,
            simpleAction("Invert") { val before = checked.toSet(); check { it.key !in before } },
        ),
        simpleAction("Expand All", AllIcons.Actions.Expandall) {
            collapsed.clear()
            TreeUtil.expandAll(tree)
        },
        simpleAction("Collapse All", AllIcons.Actions.Collapseall) { TreeUtil.collapseAll(tree, 0) },
        Separator.getInstance(),
        fetchAction,
        pullAction,
        checkoutDefaultAction,
        Separator.getInstance(),
        openAction,
        browseAction,
        popup(
            "Options", AllIcons.General.GearPlain,
            checkoutAction,
            Separator.getInstance(),
            toggle("Clone with SSH", "Use the SSH address of the repositories instead of HTTPS", { settings.cloneWithSsh }) { settings.cloneWithSsh = it },
            toggle(
                "Sign Git In with the Account", "Over HTTPS, give git the credential of the selected account, so it never asks for one",
                { settings.gitUsesAccountCredential },
            ) { settings.gitUsesAccountCredential = it },
            toggle("Prune When Fetching", "Remove remote-tracking branches deleted on the server", { settings.pruneOnSync }) { settings.pruneOnSync = it },
            toggle("Pull After Checkout", "Fast-forward the branch right after switching to it", { settings.pullAfterCheckout }) { settings.pullAfterCheckout = it },
            Separator.getInstance(),
            *listOf(1, 2, 4, 8).map { count ->
                toggle("$count at a Time", "Number of repositories processed at once", { settings.bulkParallelism == count }) { settings.bulkParallelism = count }
            }.toTypedArray(),
        ),
    )

    private fun contextMenu(): DefaultActionGroup = DefaultActionGroup(
        checkSelectedAction, uncheckSelectedAction,
        Separator.getInstance(),
        simpleAction("Clone", AllIcons.Vcs.Clone, enabled = { idle() && targets().any { it.clone == null } }) { clone(targets()) },
        fetchAction, pullAction, checkoutDefaultAction, checkoutAction,
        Separator.getInstance(),
        openAction, browseAction, revealAction, copyUrlAction,
    )

    private fun openProject(dir: File) {
        ProjectUtil.openOrImport(dir.toPath(), gitProject, true)
    }

    private fun cloneUrl(entry: RepoEntry): String =
        if (settings.cloneWithSsh && entry.repo.sshUrl.isNotBlank()) entry.repo.sshUrl else entry.repo.httpUrl.ifBlank { entry.repo.sshUrl }

    override fun doOKAction() = clone(entries.filter { it.key in checked })

    override fun dispose() {
        if (current === this) current = null
        super.dispose()
    }

    // ------------------------------------------------------------------ bulk operations

    /** Resolves, once per operation and off the UI thread, the header that signs git in with the account. */
    private fun authFactory(): (String) -> GitAuth? {
        val chosen = account.selectedItem as? Account
        val provider = provider
        if (!settings.gitUsesAccountCredential || chosen == null || provider == null) return { null }
        val header = lazy { runCatching { provider.gitAuthorization(service<CredentialService>().source(chosen, provider).get()) }.getOrNull() }
        return { url -> header.value?.let { value -> GitAuth.scope(url, chosen.serverUrl)?.let { GitAuth(it, value) } } }
    }

    private fun start(title: String, verb: String, items: List<RepoEntry>, work: (RepoEntry, (String) -> Unit) -> Outcome) {
        if (running != null || items.isEmpty()) return
        entries.forEach { it.job = null }
        runningTotal = items.size
        running = BulkRunner.run(
            gitProject, title, items, settings.bulkParallelism, work,
            onState = { entry, state ->
                entry.job = state
                repaintSoon()
            },
            onFinished = { result ->
                running = null
                val dirs = items.mapNotNull { it.clone?.dir }
                if (dirs.isNotEmpty()) LocalFileSystem.getInstance().refreshIoFiles(dirs, true, true, null)
                val details = listOfNotNull(
                    "${result.skipped} skipped".takeIf { result.skipped > 0 },
                    "${result.failed} failed".takeIf { result.failed > 0 },
                    "stopped before the end".takeIf { result.cancelled },
                ).joinToString(", ").replaceFirstChar { it.uppercase() }
                val headline = "$verb ${result.done} " + if (result.done == 1) "repository" else "repositories"
                val opened = items.singleOrNull()?.clone?.dir?.takeIf { result.done == 1 && verb == "Cloned" }
                when {
                    result.failed > 0 -> Notify.warn(gitProject, headline, details)
                    opened != null -> Notify.info(gitProject, headline, opened.path, "Open" to { openProject(opened) })
                    else -> Notify.info(gitProject, headline, details)
                }
                if (!isDisposed) {
                    directory.isEnabled = true
                    rebuildTree()
                }
            },
        )
        directory.isEnabled = false
        updateSummary()
    }

    private fun clone(items: List<RepoEntry>) {
        val base = workspace()
        if (base == null) {
            setErrorText("Choose the directory to clone into", directory)
            return
        }
        setErrorText(null)
        val wanted = items.filter { it.clone == null }
        val targets = wanted.associate { it.key to target(it, base) }
        val urls = wanted.associate { it.key to cloneUrl(it) }
        val auth = authFactory()
        start("Cloning ${wanted.size} repositories" + (sizeOf(wanted)?.let { " ($it)" } ?: ""), "Cloned", wanted) { entry, report ->
            val dir = targets.getValue(entry.key)
            val url = urls.getValue(entry.key)
            val existing = LocalClones.read(dir)
            when {
                existing != null -> {
                    entry.clone = existing
                    Outcome.Skipped("already cloned")
                }
                url.isBlank() -> Outcome.Failed("No clone address")
                dir.exists() && !dir.list().isNullOrEmpty() -> Outcome.Failed("${dir.name} exists and is not empty")
                !dir.parentFile.isDirectory && !dir.parentFile.mkdirs() -> Outcome.Failed("Cannot create ${dir.parentFile.path}")
                else -> {
                    report("cloning")
                    BulkGit.clone(gitProject, dir.parentFile, dir.name, url, auth(url), report)
                    entry.clone = LocalClones.read(dir)
                    refreshStatus(entry)
                    Outcome.Done("cloned")
                }
            }
        }
    }

    private fun cloned(): List<RepoEntry> = targets().filter { it.clone != null }

    private fun fetch() {
        val items = cloned()
        val prune = settings.pruneOnSync
        val auth = authFactory()
        start("Fetching ${items.size} repositories", "Fetched", items) { entry, report ->
            val clone = entry.clone ?: return@start Outcome.Skipped("not cloned")
            report("fetching")
            BulkGit.fetch(gitProject, clone.dir, clone.remoteUrls, prune, clone.remoteUrls.firstOrNull()?.let(auth))
            refreshStatus(entry)
            Outcome.Done(entry.status?.behind?.takeIf { it > 0 }?.let { "fetched, $it to pull" } ?: "fetched")
        }
    }

    private fun pull() {
        val items = cloned()
        val auth = authFactory()
        start("Pulling ${items.size} repositories", "Pulled", items) { entry, report ->
            val clone = entry.clone ?: return@start Outcome.Skipped("not cloned")
            val status = BulkGit.status(gitProject, clone.dir)
            when {
                status.detached -> Outcome.Skipped("detached HEAD")
                status.upstream == null -> Outcome.Skipped("${status.branch} tracks no remote branch")
                else -> {
                    report("pulling")
                    BulkGit.pull(gitProject, clone.dir, clone.remoteUrls, clone.remoteUrls.firstOrNull()?.let(auth))
                    refreshClone(entry)
                    Outcome.Done("up to date")
                }
            }
        }
    }

    /** Switches to [requested], or to the default branch of each repository when null. */
    private fun checkout(requested: String?) {
        val items = cloned()
        val pullAfter = settings.pullAfterCheckout
        val auth = authFactory()
        start("Checking out ${requested ?: "the default branch"}", "Checked out", items) { entry, report ->
            val clone = entry.clone ?: return@start Outcome.Skipped("not cloned")
            val dir = clone.dir
            val status = BulkGit.status(gitProject, dir)
            val branch = requested ?: entry.repo.defaultBranch.ifBlank { BulkGit.defaultBranch(gitProject, dir).orEmpty() }
            when {
                branch.isEmpty() -> return@start Outcome.Skipped("default branch unknown")
                status.branch != branch && status.dirty -> return@start Outcome.Skipped("local changes on ${status.branch ?: "a detached HEAD"}")
                status.branch != branch && !BulkGit.hasBranch(gitProject, dir, branch) -> return@start Outcome.Skipped("no branch $branch")
            }
            if (status.branch != branch) {
                report("checking out $branch")
                BulkGit.checkout(gitProject, dir, branch)
            }
            var result = if (status.branch == branch) "already on $branch" else "on $branch"
            if (pullAfter) {
                report("pulling $branch")
                try {
                    BulkGit.pull(gitProject, dir, clone.remoteUrls, clone.remoteUrls.firstOrNull()?.let(auth))
                    result += ", up to date"
                } catch (e: java.io.IOException) {
                    refreshClone(entry)
                    return@start Outcome.Failed("On $branch, but the pull failed: ${e.userMessage()}")
                }
            }
            refreshClone(entry)
            Outcome.Done(result)
        }
    }

    private fun refreshClone(entry: RepoEntry) {
        entry.clone = entry.clone?.dir?.let(LocalClones::read) ?: entry.clone
        refreshStatus(entry)
    }

    companion object {
        private var current: RepositoryBrowser? = null

        fun open(project: Project?) {
            current?.takeIf { !it.isDisposed }?.let {
                it.toFront()
                return
            }
            val accounts = ModuleRegistry.get().providers()
                .filter { it.supports(Capability.REPOSITORIES) }
                .flatMap { AccountStore.get().forProvider(it.id) }
            if (accounts.isEmpty()) {
                Notify.warn(project, "No account connected", "Connect an account to browse its repositories.", "Set Up…" to { SetupWizard.show(project) })
                return
            }
            RepositoryBrowser(project ?: ProjectManager.getInstance().defaultProject, accounts).also { current = it }.show()
        }
    }
}
