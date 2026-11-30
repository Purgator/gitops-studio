package io.github.purgator.gitops

import com.intellij.testFramework.junit5.TestApplication
import io.github.purgator.gitops.core.settings.GitOpsSettings
import io.github.purgator.gitops.core.workspace.FolderLayout
import io.github.purgator.gitops.core.workspace.FolderPlanner
import io.github.purgator.gitops.core.workspace.LocalClones
import io.github.purgator.gitops.core.workspace.RepoQuery
import io.github.purgator.gitops.core.workspace.WorkingCopyStatus
import io.github.purgator.gitops.core.workspace.repositoryKey
import io.github.purgator.gitops.git.BulkGit
import io.github.purgator.gitops.git.BulkRunner
import io.github.purgator.gitops.git.BulkSummary
import io.github.purgator.gitops.git.GitAuth
import io.github.purgator.gitops.git.JobState
import io.github.purgator.gitops.git.Outcome
import io.github.purgator.gitops.providers.azure.AzureDevOpsClient
import io.github.purgator.gitops.providers.azure.AzureDevOpsProvider
import io.github.purgator.gitops.providers.github.GitHubProvider
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class FolderPlannerTest {
    private fun groups(vararg names: String, min: Int = 2, depth: Int = 2) = FolderPlanner.prefixGroups(names.toList(), min, depth)

    @Test
    fun `names starting alike share a folder, whatever the separator`() {
        val groups = groups("Acme.Billing.Api", "Acme.Billing.Web", "Acme.Auth.Api", "acme-auth-web", "Tools", "infra_dns", "infra_vpn")
        assertEquals(listOf("Acme", "Acme.Billing"), groups["Acme.Billing.Api"])
        assertEquals(listOf("Acme", "Acme.Billing"), groups["Acme.Billing.Web"])
        // Words are compared without case and `.`, `-`, `_` all separate them.
        assertEquals(listOf("Acme", "Acme.Auth"), groups["Acme.Auth.Api"])
        assertEquals(listOf("Acme", "Acme.Auth"), groups["acme-auth-web"])
        assertEquals(listOf("infra"), groups["infra_dns"])
        assertNull(groups["Tools"])
    }

    @Test
    fun `a prefix shared by every repository adds no folder`() {
        val groups = groups("Acme.Billing.Api", "Acme.Billing.Web", "Acme.Auth.Api", "Acme.Auth.Web", "Acme.Portal")
        assertEquals(listOf("Acme.Billing"), groups["Acme.Billing.Api"])
        assertEquals(listOf("Acme.Auth"), groups["Acme.Auth.Web"])
        assertNull(groups["Acme.Portal"])
    }

    @Test
    fun `the folder takes the longest prefix the group shares`() {
        val groups = groups("Acme.Billing.Core.Api", "Acme.Billing.Core.Web", "Other")
        assertEquals(listOf("Acme.Billing.Core"), groups["Acme.Billing.Core.Api"])
        // A repository named like the prefix lives in the folder with the others.
        assertEquals(listOf("Acme.Billing"), groups("Acme.Billing", "Acme.Billing.Api", "Other")["Acme.Billing"])
    }

    @Test
    fun `group size and depth are settings`() {
        val names = arrayOf("a.b.c1", "a.b.c2", "a.d.e1", "a.d.e2", "a.d.e3", "z")
        assertNull(groups(*names, min = 3)["a.b.c1"]?.lastOrNull { it == "a.b" })
        assertEquals(listOf("a", "a.d"), groups(*names, min = 3)["a.d.e1"])
        assertEquals(listOf("a"), groups(*names, depth = 1)["a.d.e1"])
        assertEquals(listOf("a", "a.d", "a.d.e"), groups("a.d.e.1", "a.d.e.2", "a.d.f", "a.x", "z", depth = 3)["a.d.e.1"])
    }

    @Test
    fun `layouts combine owners and prefixes`() {
        val items = listOf(
            FolderPlanner.Item("1", "Billing", "Acme.Billing.Api"),
            FolderPlanner.Item("2", "Billing", "Acme.Billing.Web"),
            FolderPlanner.Item("3", "Billing", "Acme.Invoices.Api"),
            FolderPlanner.Item("4", "Billing", "Acme.Invoices.Web"),
            FolderPlanner.Item("5", "Platform", "Tools"),
        )
        assertEquals(emptyList<String>(), FolderPlanner.plan(items, FolderLayout.FLAT)["1"])
        assertEquals(listOf("Billing"), FolderPlanner.plan(items, FolderLayout.OWNER)["1"])
        assertEquals(listOf("Acme", "Acme.Billing"), FolderPlanner.plan(items, FolderLayout.PREFIX)["1"])
        // Inside its project every repository starts with "Acme": only what differs makes a folder.
        val combined = FolderPlanner.plan(items, FolderLayout.OWNER_PREFIX)
        assertEquals(listOf("Billing", "Acme.Billing"), combined["1"])
        assertEquals(listOf("Billing", "Acme.Invoices"), combined["4"])
        assertEquals(listOf("Platform"), combined["5"])
    }

    @Test
    fun `same name in two owners never shares a folder, and names are valid folders`() {
        val items = listOf(FolderPlanner.Item("1", "Team A", "web"), FolderPlanner.Item("2", "group/sub: x", "Web"), FolderPlanner.Item("3", "Team A", "api"))
        val plan = FolderPlanner.plan(items, FolderLayout.FLAT)
        assertEquals(listOf("Team A"), plan["1"])
        assertEquals(listOf("group", "sub_ x"), plan["2"])
        assertEquals(emptyList<String>(), plan["3"])
        assertEquals("a_b", FolderPlanner.sanitize("a?b. "))
    }

    @Test
    fun `the defaults group by owner and prefix and leave git its own credentials`() {
        assertEquals(FolderLayout.OWNER_PREFIX, FolderLayout.of("nonsense"))
        assertEquals(FolderLayout.OWNER_PREFIX.name, GitOpsSettings.State().workspaceLayout)
        assertFalse(GitOpsSettings.State().gitUsesAccountCredential)
    }
}

class LocalClonesTest {
    private fun repository(dir: Path, url: String, head: String = "ref: refs/heads/main\n") {
        val git = Files.createDirectories(dir.resolve(".git"))
        Files.writeString(git.resolve("HEAD"), head)
        Files.writeString(
            git.resolve("config"),
            "[core]\n\tbare = false\n[remote \"upstream\"]\n\turl = https://example.com/up.git\n[remote \"origin\"]\n\turl = $url\n\tfetch = +refs/heads/*:refs/remotes/origin/*\n[branch \"main\"]\n\tremote = origin\n",
        )
    }

    @Test
    fun `finds working copies wherever they sit and reads them without git`(@TempDir root: Path) {
        repository(root.resolve("flat"), "https://dev.azure.com/acme/Proj/_git/flat")
        repository(root.resolve("Proj/Acme.Billing/Acme.Billing.Api"), "git@ssh.dev.azure.com:v3/acme/Proj/Acme.Billing.Api", "0123456789abcdef\n")
        // Not searched: nested in a working copy, hidden, or a dependency folder.
        repository(root.resolve("flat/nested"), "https://example.com/nested.git")
        repository(root.resolve(".cache/hidden"), "https://example.com/hidden.git")
        repository(root.resolve("node_modules/dep"), "https://example.com/dep.git")
        Files.createDirectories(root.resolve("empty/folder"))

        val clones = LocalClones.scan(root.toFile()).associateBy { it.dir.name }
        assertEquals(setOf("flat", "Acme.Billing.Api"), clones.keys)
        assertEquals("main", clones.getValue("flat").branch)
        assertEquals(listOf("https://dev.azure.com/acme/Proj/_git/flat", "https://example.com/up.git"), clones.getValue("flat").remoteUrls)
        assertNull(clones.getValue("Acme.Billing.Api").branch)
        assertTrue(LocalClones.scan(root.toFile(), maxDepth = 1).map { it.dir.name } == listOf("flat"))
        assertNull(LocalClones.read(root.resolve("empty").toFile()))
    }

    @Test
    fun `a clone is recognised whatever address it was cloned from`() {
        fun key(url: String) = repositoryKey(AzureDevOpsProvider, listOf("https://dev.azure.com/acme"), url)
        val expected = "acme/my project/web"
        assertEquals(expected, key("https://acme@dev.azure.com/acme/My%20Project/_git/Web"))
        assertEquals(expected, key("git@ssh.dev.azure.com:v3/acme/My%20Project/web"))
        assertEquals(expected, key("https://acme.visualstudio.com/My%20Project/_git/web"))
        assertNull(key("https://github.com/acme/web.git"))
        assertEquals("acme//web", repositoryKey(GitHubProvider, emptyList(), "git@github.com:Acme/Web.git"))
    }

    @Test
    fun `reads branch, upstream, distance and local changes from git status`() {
        val status = WorkingCopyStatus.parse(
            listOf(
                "# branch.oid 1f2e3d", "# branch.head feature/x", "# branch.upstream origin/feature/x", "# branch.ab +2 -5",
                "1 .M N... 100644 100644 100644 abc def src/a.txt",
            ),
        )
        assertEquals(WorkingCopyStatus("feature/x", "origin/feature/x", 2, 5, true), status)
        val detached = WorkingCopyStatus.parse(listOf("# branch.oid 1f2e3d", "# branch.head (detached)"))
        assertTrue(detached.detached)
        assertFalse(detached.dirty)
        assertNull(detached.upstream)
    }

    @Test
    fun `the filter requires every word, excludes and understands wildcards`() {
        fun matches(query: String, name: String) = RepoQuery(query).matches(name)
        assertTrue(RepoQuery("  ").isEmpty)
        assertTrue(matches("billing API", "Proj/Acme.Billing.Api"))
        assertFalse(matches("billing web", "Proj/Acme.Billing.Api"))
        assertTrue(matches("billing -test", "Proj/Acme.Billing.Api"))
        assertFalse(matches("billing -test", "Proj/Acme.Billing.Tests"))
        assertFalse(matches("!proj", "Proj/Acme.Billing.Api"))
        assertTrue(matches("acme.*.api", "Proj/Acme.Billing.Api"))
        assertFalse(matches("acme.*.api", "Proj/AcmeXBillingXApi"))
        assertTrue(matches("acme-billing", "acme-billing-api"))
    }

    @Test
    fun `the account credential is scoped to its organisation and never leaves HTTPS`() {
        assertEquals("https://dev.azure.com/acme", GitAuth.scope("https://acme@dev.azure.com/acme/Proj/_git/web", "https://dev.azure.com/acme"))
        // Another organisation on the same host gets no narrower match than its own host.
        assertEquals("https://dev.azure.com", GitAuth.scope("https://dev.azure.com/other/Proj/_git/web", "https://dev.azure.com/acme"))
        assertEquals("https://acme.visualstudio.com", GitAuth.scope("https://acme.visualstudio.com/Proj/_git/web", "https://dev.azure.com/acme"))
        assertEquals("https://git.acme.io:8443", GitAuth.scope("https://git.acme.io:8443/team/web.git", "https://git.acme.io:8443"))
        assertNull(GitAuth.scope("git@ssh.dev.azure.com:v3/acme/Proj/web", "https://dev.azure.com/acme"))
        val env = GitAuth("https://dev.azure.com/acme", "Basic abc").environment()
        assertEquals("http.https://dev.azure.com/acme.extraheader", env["GIT_CONFIG_KEY_0"])
        assertEquals("Authorization: Basic abc", env["GIT_CONFIG_VALUE_0"])
        assertEquals("1", env["GIT_CONFIG_COUNT"])
        assertNull(GitHubProvider.gitAuthorization(io.github.purgator.gitops.core.provider.Secret("", "t")))
        assertTrue(AzureDevOpsProvider.gitAuthorization(io.github.purgator.gitops.core.provider.Secret("", "pat"))!!.startsWith("Basic "))
    }

    @Test
    fun `the organisation listing carries what the browser shows`() {
        val transport = FakeTransport().on(
            "GET", "_apis/git/repositories",
            """{"value":[
                {"name":"Web","defaultBranch":"refs/heads/master","size":5242880,"isFork":true,"remoteUrl":"https://acme@dev.azure.com/acme/Proj/_git/Web",
                 "sshUrl":"git@ssh.dev.azure.com:v3/acme/Proj/Web","webUrl":"https://dev.azure.com/acme/Proj/_git/Web","project":{"name":"Proj"}},
                {"name":"Old","isDisabled":true,"project":{"name":"Proj"}},
                {"name":"Empty","remoteUrl":"https://acme@dev.azure.com/acme/Other%20Proj/_git/Empty","project":{"name":"Other Proj"}}]}""",
        )
        val repos = AzureDevOpsClient("https://dev.azure.com/acme", transport, FixedSecret("pat")).listRepositories("")
        assertEquals(listOf("Other Proj/Empty", "Proj/Web"), repos.map { it.fullName })
        val web = repos.last()
        assertEquals("Proj", web.owner)
        assertEquals("Web", web.name)
        assertEquals("master", web.defaultBranch)
        assertEquals(5120L, web.sizeKb)
        assertTrue(web.fork)
        assertEquals("", repos.first().defaultBranch)
    }
}

/** The bulk operations against what the installed git really does. Skipped where git is missing. */
@TestApplication
class BulkGitTest {
    private fun git(dir: File, vararg args: String): List<String>? = runCatching {
        val command = listOf("git", "-c", "user.name=Ann Lee", "-c", "user.email=ann@example.com", "-c", "commit.gpgsign=false") + args
        val process = ProcessBuilder(command).directory(dir).redirectErrorStream(true).start()
        val output = process.inputStream.bufferedReader().readLines()
        if (process.waitFor(60, TimeUnit.SECONDS) && process.exitValue() == 0) output else null
    }.getOrNull()

    private fun commit(dir: File, file: String, text: String) {
        File(dir, file).writeText(text)
        assertNotNull(git(dir, "add", "."))
        assertNotNull(git(dir, "commit", "-q", "-m", "Change $file"))
    }

    @Test
    fun `clones, fetches, checks out and pulls plain directories`(@TempDir temp: Path) {
        val origin = Files.createDirectories(temp.resolve("origin")).toFile()
        assumeTrue(git(origin, "init", "-q", "-b", "master") != null, "git is not available")
        commit(origin, "a.txt", "one\n")
        assertNotNull(git(origin, "branch", "develop"))
        val workspace = Files.createDirectories(temp.resolve("work/Group")).toFile()

        val steps = ArrayList<String>()
        BulkGit.clone(null, workspace, "copy", origin.path, null) { synchronized(steps) { steps += it } }
        val copy = File(workspace, "copy")
        val clone = LocalClones.read(copy)!!
        assertEquals("master", clone.branch)
        assertEquals(1, clone.remoteUrls.size)
        assertEquals("master", BulkGit.defaultBranch(null, copy))
        assertEquals(WorkingCopyStatus("master", "origin/master"), BulkGit.status(null, copy))

        // A second clone into the same folder fails with what git says, not with a stack trace.
        val failure = runCatching { BulkGit.clone(null, workspace, "copy", origin.path, null) {} }.exceptionOrNull()
        assertTrue(failure is java.io.IOException && "already exists" in failure.message.orEmpty(), failure.toString())

        commit(origin, "a.txt", "one\ntwo\n")
        BulkGit.fetch(null, copy, clone.remoteUrls, prune = true, auth = null)
        assertEquals(1, BulkGit.status(null, copy).behind)
        BulkGit.pull(null, copy, clone.remoteUrls, null)
        assertEquals(0, BulkGit.status(null, copy).behind)
        assertEquals("one\ntwo\n", File(copy, "a.txt").readText().replace("\r\n", "\n"))

        assertTrue(BulkGit.hasBranch(null, copy, "develop"))
        assertFalse(BulkGit.hasBranch(null, copy, "nope"))
        BulkGit.checkout(null, copy, "develop")
        assertEquals("develop", LocalClones.read(copy)!!.branch)
        File(copy, "a.txt").writeText("local edit\n")
        assertTrue(BulkGit.status(null, copy).dirty)
    }

    @Test
    fun `a bulk run reports every repository and survives failures`() {
        val states = ConcurrentHashMap<Int, MutableList<JobState>>()
        val finished = CountDownLatch(1)
        var summary: BulkSummary? = null
        BulkRunner.run(
            null, "Testing", (1..9).toList(), 3,
            work = { item, report ->
                report("step")
                when {
                    item % 3 == 0 -> throw java.io.IOException("boom $item")
                    item % 3 == 1 -> Outcome.Done("ok")
                    else -> Outcome.Skipped("not needed")
                }
            },
            onState = { item, state -> states.computeIfAbsent(item) { java.util.Collections.synchronizedList(ArrayList()) } += state },
            onFinished = {
                summary = it
                finished.countDown()
            },
        )
        finished.await(30, TimeUnit.SECONDS)
        val result = summary
        assertNotNull(result, "the run did not finish")
        assertEquals(listOf(3, 3, 3, false), listOf(result!!.done, result.skipped, result.failed, result.cancelled))
        assertEquals(9, states.size)
        for ((item, history) in states) {
            assertTrue(history.first() is JobState.Queued, "item $item")
            assertEquals("step", (history.last { it is JobState.Running } as JobState.Running).text)
            val outcome = (history.last() as JobState.Finished).outcome
            if (item % 3 == 0) assertEquals("boom $item", (outcome as Outcome.Failed).text)
        }
    }
}
