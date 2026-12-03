package io.github.purgator.gitops

import com.intellij.testFramework.junit5.TestApplication
import io.github.purgator.gitops.core.http.parseJson
import io.github.purgator.gitops.core.http.str
import io.github.purgator.gitops.core.model.NewRepository
import io.github.purgator.gitops.git.BulkGit
import io.github.purgator.gitops.git.RepositoryPublisher
import io.github.purgator.gitops.providers.azure.AzureDevOpsClient
import io.github.purgator.gitops.providers.bitbucket.BitbucketClient
import io.github.purgator.gitops.providers.gitea.GiteaClient
import io.github.purgator.gitops.providers.github.GitHubClient
import io.github.purgator.gitops.providers.gitlab.GitLabClient
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit

/** Where each service lets an account create a repository, and the request that creates it. */
class CreateRepositoryTest {
    @Test
    fun `github creates under the user or under an organisation`() {
        val transport = FakeTransport()
            .on("GET", "/user", """{"login":"ann"}""")
            .on("GET", "/user/orgs", """[{"login":"acme"}]""")
            .on("POST", "/user/repos", """{"full_name":"ann/app","clone_url":"https://github.com/ann/app.git","ssh_url":"git@github.com:ann/app.git","private":true}""")
            .on("POST", "/orgs/acme/repos", """{"full_name":"acme/app","clone_url":"https://github.com/acme/app.git"}""")
        val client = GitHubClient("https://github.com", transport, FixedSecret())
        assertEquals(listOf("ann", "acme"), client.listOwners())

        val mine = client.createRepository(NewRepository("ann", "app", "An app", private = true))
        assertEquals("ann/app", mine.fullName)
        assertEquals("git@github.com:ann/app.git", mine.sshUrl)
        val body = parseJson(transport.last("POST", "/user/repos").body!!)
        assertEquals("app", body.str("name"))
        assertEquals("An app", body.str("description"))
        assertEquals("true", body.str("private"))

        assertEquals("acme/app", client.createRepository(NewRepository("acme", "app", private = false)).fullName)
        assertEquals("false", parseJson(transport.last("POST", "/orgs/acme/repos").body!!).str("private"))
    }

    @Test
    fun `azure devops creates in a project and sends the name only`() {
        val transport = FakeTransport()
            .on("GET", "_apis/projects", """{"value":[{"name":"Tools"},{"name":"Billing Team"}]}""")
            .on(
                "POST", "Billing%20Team/_apis/git/repositories",
                """{"name":"app","remoteUrl":"https://acme@dev.azure.com/acme/Billing%20Team/_git/app",
                    "sshUrl":"git@ssh.dev.azure.com:v3/acme/Billing%20Team/app","webUrl":"https://dev.azure.com/acme/Billing%20Team/_git/app",
                    "project":{"name":"Billing Team"}}""",
            )
        val client = AzureDevOpsClient("https://dev.azure.com/acme", transport, FixedSecret("pat"))
        assertEquals(listOf("Billing Team", "Tools"), client.listOwners())

        val created = client.createRepository(NewRepository("Billing Team", "app", "ignored"))
        assertEquals("Billing Team/app", created.fullName)
        assertEquals("https://acme@dev.azure.com/acme/Billing%20Team/_git/app", created.httpUrl)
        val request = transport.last("POST", "_apis/git/repositories")
        assertTrue("api-version=" in request.url)
        assertEquals("""{"name":"app"}""", request.body)
        assertThrows(IOException::class.java) { client.createRepository(NewRepository("", "app")) }
    }

    @Test
    fun `gitlab resolves the namespace and lists the user first`() {
        val transport = FakeTransport()
            .on("GET", "/namespaces", """[{"id":7,"kind":"group","full_path":"acme/team"},{"id":3,"kind":"user","full_path":"ann"}]""")
            .on("GET", "/namespaces/acme%2Fteam", """{"id":7,"full_path":"acme/team"}""")
            .on("POST", "/projects", """{"path_with_namespace":"acme/team/app","http_url_to_repo":"https://gitlab.com/acme/team/app.git","visibility":"private"}""")
        val client = GitLabClient("https://gitlab.com", transport, FixedSecret())
        assertEquals(listOf("ann", "acme/team"), client.listOwners())

        val created = client.createRepository(NewRepository("acme/team", "app"))
        assertEquals("acme/team/app", created.fullName)
        assertTrue(created.private)
        val body = parseJson(transport.last("POST", "/projects").body!!)
        assertEquals("7", body.str("namespace_id"))
        assertEquals("app", body.str("path"))
        assertEquals("private", body.str("visibility"))
    }

    @Test
    fun `bitbucket creates in a workspace under a url-safe slug`() {
        val transport = FakeTransport()
            .on("GET", "/workspaces", """{"values":[{"slug":"acme"}]}""")
            .on(
                "POST", "/repositories/acme/my-app",
                """{"full_name":"acme/my-app","is_private":true,"links":{"clone":[{"name":"https","href":"https://ann@bitbucket.org/acme/my-app.git"},
                    {"name":"ssh","href":"git@bitbucket.org:acme/my-app.git"}],"html":{"href":"https://bitbucket.org/acme/my-app"}}}""",
            )
        val client = BitbucketClient("https://bitbucket.org", transport, FixedSecret("t", "ann"))
        assertEquals(listOf("acme"), client.listOwners())

        val created = client.createRepository(NewRepository("acme", "My App"))
        assertEquals("https://bitbucket.org/acme/my-app.git", created.httpUrl)
        val body = parseJson(transport.last("POST", "/repositories/acme/my-app").body!!)
        assertEquals("git", body.str("scm"))
        assertEquals("My App", body.str("name"))
    }

    @Test
    fun `gitea creates under the user or under an organisation`() {
        val transport = FakeTransport()
            .on("GET", "/user", """{"login":"ann"}""")
            .on("GET", "/user/orgs", """[{"username":"acme"}]""")
            .on("POST", "/user/repos", """{"full_name":"ann/app","clone_url":"https://codeberg.org/ann/app.git"}""")
            .on("POST", "/orgs/acme/repos", """{"full_name":"acme/app","clone_url":"https://codeberg.org/acme/app.git"}""")
        val client = GiteaClient("https://codeberg.org", transport, FixedSecret())
        assertEquals(listOf("ann", "acme"), client.listOwners())
        assertEquals("ann/app", client.createRepository(NewRepository("ann", "app")).fullName)
        assertEquals("acme/app", client.createRepository(NewRepository("acme", "app")).fullName)
    }
}

/** Publishing against what the installed git really does, with a bare repository standing for the service. */
@TestApplication
class RepositoryPublisherTest {
    private fun git(dir: File, vararg args: String): List<String>? = runCatching {
        val command = listOf("git", "-c", "user.name=Ann Lee", "-c", "user.email=ann@example.com", "-c", "commit.gpgsign=false") + args
        val process = ProcessBuilder(command).directory(dir).redirectErrorStream(true).start()
        val output = process.inputStream.bufferedReader().readLines()
        if (process.waitFor(60, TimeUnit.SECONDS) && process.exitValue() == 0) output else null
    }.getOrNull()

    /** A service whose only repository lives in [bare]. */
    private fun client(bare: File, transport: FakeTransport = FakeTransport()): GiteaClient {
        val url = bare.path.replace('\\', '/')
        transport.on("GET", "/user", """{"login":"ann"}""")
            .on("POST", "/user/repos", """{"full_name":"ann/app","clone_url":"$url","html_url":"https://example.com/ann/app"}""")
        return GiteaClient("https://example.com", transport, FixedSecret())
    }

    private fun bare(temp: Path): File {
        val dir = Files.createDirectories(temp.resolve("server/app.git")).toFile()
        assumeTrue(git(dir, "init", "-q", "--bare") != null, "git is not available")
        return dir
    }

    @Test
    fun `a plain directory becomes a repository with the new one as origin`(@TempDir temp: Path) {
        val bare = bare(temp)
        val dir = Files.createDirectories(temp.resolve("work/app")).toFile()
        File(dir, "a.txt").writeText("one\n")
        val steps = ArrayList<String>()
        val transport = FakeTransport()

        val done = RepositoryPublisher.publish(null, dir, client(bare, transport), NewRepository("ann", "app"), ssh = false, push = true) { steps += it }

        assertTrue(BulkGit.isRepository(dir))
        assertEquals(listOf("origin"), BulkGit.remotes(null, dir))
        assertEquals("ann/app", done.repository.fullName)
        // Nothing was committed, so there is nothing to push, and that is not an error.
        assertNull(done.pushedBranch)
        assertNull(done.pushError)
        assertFalse(BulkGit.hasCommits(null, dir))
        assertTrue(steps.first().startsWith("Creating the git repository"))

        // A second attempt must not create another repository on the service.
        assertThrows(IOException::class.java) {
            RepositoryPublisher.publish(null, dir, client(bare, transport), NewRepository("ann", "app"), ssh = false, push = true)
        }
        assertEquals(1, transport.count("POST", "/user/repos"))
    }

    @Test
    fun `the current branch is pushed and tracks the remote`(@TempDir temp: Path) {
        val bare = bare(temp)
        val dir = Files.createDirectories(temp.resolve("work/app")).toFile()
        assertNotNull(git(dir, "init", "-q", "-b", "trunk"))
        File(dir, "a.txt").writeText("one\n")
        assertNotNull(git(dir, "add", "."))
        assertNotNull(git(dir, "commit", "-q", "-m", "First"))

        val done = RepositoryPublisher.publish(null, dir, client(bare), NewRepository("ann", "app"), ssh = false, push = true)

        assertNull(done.pushError)
        assertEquals("trunk", done.pushedBranch)
        assertEquals(git(dir, "rev-parse", "HEAD"), git(bare, "rev-parse", "refs/heads/trunk"))
        assertEquals(listOf("origin/trunk"), git(dir, "rev-parse", "--abbrev-ref", "trunk@{upstream}"))
    }

    @Test
    fun `a push that fails leaves the repository published and says why`(@TempDir temp: Path) {
        val dir = Files.createDirectories(temp.resolve("work/app")).toFile()
        assumeTrue(git(dir, "init", "-q", "-b", "trunk") != null, "git is not available")
        File(dir, "a.txt").writeText("one\n")
        assertNotNull(git(dir, "add", "."))
        assertNotNull(git(dir, "commit", "-q", "-m", "First"))
        val nowhere = temp.resolve("server/missing.git").toFile()

        val done = RepositoryPublisher.publish(null, dir, client(nowhere), NewRepository("ann", "app"), ssh = false, push = true)

        assertNull(done.pushedBranch)
        assertNotNull(done.pushError)
        assertEquals(listOf("origin"), BulkGit.remotes(null, dir))
    }
}
