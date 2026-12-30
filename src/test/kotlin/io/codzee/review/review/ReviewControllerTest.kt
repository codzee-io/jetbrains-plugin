package io.codzee.review.review

import io.codzee.review.api.ApiAnswer
import io.codzee.review.api.ApiRequest
import io.codzee.review.api.CodzeeApi
import io.codzee.review.api.Scope
import io.codzee.review.auth.AccountController
import io.codzee.review.auth.AuthState
import io.codzee.review.auth.MemoryStore
import io.codzee.review.git.ChangeCollector
import io.codzee.review.git.ProcessGitRunner
import io.codzee.review.git.TestRepo
import io.codzee.review.git.TestRepos
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.IOException
import java.nio.file.Path
import java.util.Collections

private val TOKEN = "czed_" + "t".repeat(43)
private const val FINDING = """{"file":"a.txt","line":1,"startLine":null,"severity":"major","category":"bug","body":"**Bad.** x","suggestion":"ONE"}"""
private val RUNNING = ApiAnswer(200, """{"status":"running","summary":null,"message":null,"findings":[]}""")
private val DONE = ApiAnswer(200, """{"status":"done","summary":"s","message":null,"findings":[$FINDING]}""")

class FakeMemory : ReviewMemory {
    override var consented = true
    val saved = Collections.synchronizedMap(mutableMapOf<Path, SavedReview>())
    private val scopes = mutableMapOf<Path, Scope>()
    override fun last(root: Path) = saved[root]
    override fun save(root: Path, review: SavedReview) { saved[root] = review }
    override fun forget() = saved.clear()
    override fun scope(root: Path) = scopes[root] ?: Scope.ALL
    override fun setScope(root: Path, scope: Scope) { scopes[root] = scope }
}

class ReviewControllerTest {
    private val repos = TestRepos()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val requests = java.util.concurrent.CopyOnWriteArrayList<ApiRequest>(listOf())
    private val sleeps = java.util.concurrent.CopyOnWriteArrayList<Long>(listOf())
    private val store = MemoryStore(TOKEN)
    private val memory = FakeMemory()
    private lateinit var repo: TestRepo

    // What the pretend Codzee answers. `results` are taken in order and the last one repeats.
    @Volatile private var left = 14
    @Volatile private var start: Any = ApiAnswer(200, """{"id":"rev_1"}""")
    private val results = java.util.concurrent.CopyOnWriteArrayList<Any>(listOf(DONE))
    @Volatile private var now = 0L
    @Volatile private var sleep: suspend (Long) -> Unit = { sleeps += it; now += it }
    @Volatile private var confirm: suspend () -> Boolean = { error("not expected to ask") }
    @Volatile private var trusted = true
    @Volatile private var prepare: suspend () -> Unit = {}
    private lateinit var account: AccountController

    @Before fun setUp() { repo = repos.make(); repo.put("a.txt", "one\ntwo\nthree\n") }
    @After fun tearDown() { scope.cancel(); repos.delete() }

    private fun controller(folders: List<Path> = listOf(repo.work)): ReviewController {
        val api = CodzeeApi("https://api.codzee.io", "1", { r ->
            requests += r
            val answer = when {
                r.url.endsWith("/me") -> ApiAnswer(200, """{"workspace":"A","login":"d","limit":20,"used":6,"left":$left,"resetsAt":"2027-01-01T00:00:00.000Z"}""")
                r.method == "POST" -> start
                r.method == "DELETE" -> ApiAnswer(200, """{"ok":true}""")
                else -> if (results.size > 1) results.removeAt(0) else results[0]
            }
            if (answer is IOException) throw answer
            answer as ApiAnswer
        })
        account = AccountController(api, store, scope, { "x" }, {})
        account.load()
        return ReviewController(api, account, ChangeCollector(ProcessGitRunner()), memory, scope,
            folders = { folders }, trusted = { trusted }, prepare = { prepare() }, confirm = { confirm() }, now = { now }, sleep = { sleep(it) })
    }

    private suspend fun ReviewController.reach(match: (ReviewState) -> Boolean): ReviewState = withTimeout(8_000) { state.first(match) }
    private suspend fun ReviewController.finish() = reach { it.progress == null && (it.review != null || it.error != null || it.note != null) }
    private fun starts() = requests.count { it.method == "POST" }

    @Test fun `a review sends the changes, waits and shows the findings`() = runBlocking {
        results.add(0, RUNNING)
        val c = controller()
        c.review()
        val s = c.finish()
        assertEquals("rev_1", s.review!!.id)
        assertEquals("a.txt", s.review!!.findings.single().file)
        assertEquals("one\ntwo\nthree\n", s.review!!.sent["a.txt"])
        assertEquals(listOf(5000L, 5000L), sleeps.toList())
        assertEquals(1, starts())
    }

    @Test fun `two clicks start one review`() = runBlocking {
        val c = controller()
        repeat(5) { c.review() }
        c.finish()
        assertEquals(1, starts())
    }

    @Test fun `text saved just before collecting is included`() = runBlocking {
        prepare = { repo.put("a.txt", "unsaved text\n") }
        val c = controller()
        c.review()
        assertEquals("unsaved text\n", c.finish().review!!.sent["a.txt"])
    }

    @Test fun `a lost answer is never sent again`() = runBlocking {
        for (lost in listOf(IOException("x"), ApiAnswer(502, ""), ApiAnswer(200, "<html>"))) {
            requests.clear()
            start = lost
            val c = controller()
            c.review()
            assertEquals("Codzee didn't confirm the review. Check your reviews left before you try again.", c.finish().error)
            assertEquals(1, starts())
        }
    }

    @Test fun `the same changes load the earlier review and use none`() = runBlocking {
        val c = controller()
        c.review(); c.finish()
        c.review()
        val s = c.reach { it.progress == null && it.note != null }
        assertEquals("No review was used: these changes were already reviewed.", s.note)
        assertEquals("rev_1", s.review!!.id)
        assertEquals(1, starts())
    }

    @Test fun `the same changes still running are waited for`() = runBlocking {
        val c = controller()
        val waiting = CompletableDeferred<Unit>()
        results[0] = RUNNING
        sleep = { waiting.complete(Unit); awaitCancellation() }
        c.review(); waiting.await()
        c.stopWaiting()
        assertTrue(c.reach { it.progress == null && it.note != null }.note!!.startsWith("Stopped waiting."))
        sleep = {}
        results[0] = DONE
        results.add(0, RUNNING)
        c.review()
        assertEquals("rev_1", c.reach { it.review != null }.review!!.id)
        assertEquals(1, starts())
    }

    @Test fun `an earlier review that failed or is gone does not block a new one, a network error does`() = runBlocking {
        val c = controller()
        c.review(); c.finish()
        for ((old, expected) in listOf(ApiAnswer(200, """{"status":"failed","findings":[]}""") to 2, ApiAnswer(404, """{"message":"Review not found"}""") to 3, IOException("x") to 3)) {
            results.clear(); results.add(old); results.add(DONE)
            c.review()
            c.reach { it.progress != null || it.error != null || starts() == expected }
            c.finish()
            assertEquals(expected, starts())
        }
    }

    @Test fun `none left never starts`() = runBlocking {
        left = 0
        val c = controller()
        c.review()
        assertEquals("No editor reviews left. Resets 1 January.", c.finish().error)
        assertEquals(0, starts())
    }

    @Test fun `asks before the first review only, and no means nothing is sent`() = runBlocking {
        memory.consented = false
        var asked = 0
        confirm = { asked++; false }
        val c = controller()
        c.review()
        c.reach { asked == 1 && it.progress == null }
        assertEquals(0, starts())
        assertFalse(memory.consented)
        confirm = { asked++; true }
        c.review(); c.finish()
        c.review(); c.reach { it.note != null }
        assertEquals(2, asked)
    }

    @Test fun `refusals show Codzee's words, and an unconnected repository offers the website`() = runBlocking {
        start = ApiAnswer(404, """{"message":"Connect this repository to Codzee first"}""")
        val c = controller()
        c.review()
        val s = c.finish()
        assertEquals("Connect this repository to Codzee first", s.error)
        assertTrue(s.connect)
        start = ApiAnswer(409, """{"message":"Reviews are paused for this repository"}""")
        c.review()
        assertFalse(c.reach { it.error?.startsWith("Reviews are paused") == true }.connect)
    }

    @Test fun `waiting survives network errors and 429, up to a limit`() = runBlocking {
        results.clear(); repeat(5) { results.add(IOException("x")) }; results.add(ApiAnswer(429, "")); results.add(DONE)
        val c = controller()
        c.review()
        assertEquals("rev_1", c.finish().review!!.id)
        assertEquals(List(6) { 5000L } + 10_000L + 5000L, sleeps.toList())

        repo.put("a.txt", "again\n"); results.clear(); results.add(IOException("x")); sleeps.clear()
        c.review()
        assertTrue(c.reach { it.error != null }.error!!.startsWith("Could not reach Codzee"))
        assertEquals(6, sleeps.size)
    }

    @Test fun `waiting stops after 20 minutes`() = runBlocking {
        results[0] = RUNNING
        val c = controller()
        c.review()
        assertTrue(c.finish().error!!.contains("longer than expected"))
        assertEquals(20 * 60_000L, now)
    }

    @Test fun `401 while waiting signs out and clears the findings`() = runBlocking {
        val c = controller()
        c.review(); c.finish()
        repo.put("a.txt", "again\n"); results[0] = ApiAnswer(401, "")
        c.review()
        assertNull(c.reach { it.review == null && it.progress == null }.review)
        assertEquals(AuthState.SignedOut("Not signed in to Codzee. Click Sign in."), withTimeout(5000) { account.state.first { it is AuthState.SignedOut } })
        assertNull(store.saved)
        assertTrue(memory.saved.isEmpty())
    }

    @Test fun `signing out while waiting stops it`() = runBlocking {
        val waiting = CompletableDeferred<Unit>()
        results[0] = RUNNING
        sleep = { waiting.complete(Unit); awaitCancellation() }
        val c = controller()
        c.review(); waiting.await()
        account.signOut()
        assertNull(c.reach { it.progress == null }.review)
    }

    @Test fun `a review that failed says so`() = runBlocking {
        results[0] = ApiAnswer(200, """{"status":"failed","message":"Codzee couldn't finish this review.","findings":[]}""")
        val c = controller()
        c.review()
        assertEquals("Codzee couldn't finish this review.", c.finish().error)
    }

    @Test fun `after a restart the findings load again by id, without the code`() = runBlocking {
        val first = controller()
        first.review(); first.finish()
        val again = controller()
        again.refresh()
        val r = again.reach { it.review != null }.review!!
        assertEquals("rev_1", r.id)
        assertTrue(r.sent.isEmpty())
        assertEquals(contentHash("one\ntwo\nthree\n"), r.sentHashes["a.txt"])
        assertEquals(1, starts())
    }

    @Test fun `git is not run in a project that isn't trusted`() = runBlocking {
        trusted = false
        val c = controller()
        c.refresh()
        assertFalse(c.reach { !it.trusted }.trusted)
        c.review()
        Thread.sleep(200)
        assertEquals(0, starts())
        assertNull(c.state.value.repo)
    }

    @Test fun `the scope is remembered for each repository, and each repository can be chosen`() = runBlocking {
        val other = repos.make()
        val c = controller(listOf(repo.work.resolve(".git/.."), repo.work, other.work, repos.folder()))
        c.refresh()
        val s = c.reach { it.scopes != null }
        assertEquals(listOf(repo.work, other.work), s.repos)
        assertEquals(repo.work, s.repo)
        assertNull(s.scopes!![Scope.ALL])
        c.chooseScope(Scope.UNCOMMITTED)
        c.chooseRepo(other.work)
        assertEquals(Scope.ALL, c.reach { it.repo == other.work && it.scopes != null }.scope)
        c.chooseRepo(repo.work)
        assertEquals(Scope.UNCOMMITTED, c.reach { it.repo == repo.work && it.scopes != null }.scope)
    }

    @Test fun `no repository has its own message`() = runBlocking {
        val c = controller(listOf(repos.folder()))
        c.review()
        assertEquals("Open a project that is a git repository, then try again.", c.finish().error)
    }

    @Test fun `what is saved holds no code`() = runBlocking {
        val c = controller()
        c.review(); c.finish()
        val saved = memory.saved.values.single()
        assertEquals(setOf("a.txt"), saved.files.keys)
        assertFalse(saved.toString().contains("three"))
        assertEquals(64, saved.requestHash.length)
    }
}
