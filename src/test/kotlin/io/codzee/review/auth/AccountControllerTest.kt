package io.codzee.review.auth

import io.codzee.review.api.ApiAnswer
import io.codzee.review.api.ApiRequest
import io.codzee.review.api.CodzeeApi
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
import org.junit.Test
import java.io.IOException

private val TOKEN = "czed_" + "t".repeat(43)
private const val ME = """{"workspace":"Acme","login":"dev","limit":20,"used":6,"left":14,"resetsAt":"2027-01-01T00:00:00.000Z"}"""
private const val PENDING = """{"error":"authorization_pending"}"""
private const val EXPIRED_TEXT = "The sign-in code expired. Click Sign in for a new one."

class MemoryStore(@Volatile var saved: String? = null) : TokenStore {
    override fun get() = saved
    override fun set(token: String?) { saved = token }
}

class AccountControllerTest {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val opened = java.util.concurrent.CopyOnWriteArrayList<String>(listOf())
    private val sleeps = java.util.concurrent.CopyOnWriteArrayList<Long>(listOf())
    private val requests = java.util.concurrent.CopyOnWriteArrayList<ApiRequest>(listOf())
    @Volatile private var now = 0L

    @After fun stop() = scope.cancel()

    /** Answers by path; the polls are taken in order and the last one repeats. */
    private fun controller(
        store: TokenStore,
        polls: List<Any> = emptyList(),
        me: Any = ApiAnswer(200, ME),
        revoke: Any = ApiAnswer(200, """{"ok":true}"""),
        start: Any = ApiAnswer(200, """{"deviceCode":"${"d".repeat(43)}","userCode":"WDJB-MJHT","verificationUri":"https://www.codzee.io/activate","verificationUriComplete":"https://www.codzee.io/activate?code=WDJB-MJHT","interval":5,"expiresIn":600}"""),
        sleep: suspend (Long) -> Unit = { sleeps += it; now += it },
    ): AccountController {
        val left = polls.toMutableList()
        val api = CodzeeApi("https://api.codzee.io", "1", { r ->
            requests += r
            val answer = when {
                r.url.endsWith("/device/start") -> start
                r.url.endsWith("/device/token") -> if (left.size > 1) left.removeAt(0) else left.first()
                r.url.endsWith("/me") -> me
                else -> revoke
            }
            if (answer is IOException) throw answer
            answer as ApiAnswer
        })
        return AccountController(api, store, scope, { "IDE on mac" }, { opened += it }, { now }, sleep)
    }

    private suspend inline fun <reified T : AuthState> AccountController.reach(crossinline match: (T) -> Boolean = { true }): T =
        withTimeout(5_000) { state.first { it is T && match(it) } as T }

    @Test fun `signing in opens the browser, saves the token and loads the account`() = runBlocking {
        val store = MemoryStore()
        val c = controller(store, listOf(ApiAnswer(400, PENDING), ApiAnswer(200, """{"token":"$TOKEN"}""")))
        c.signIn()
        val s = c.reach<AuthState.SignedIn> { it.account != null }
        assertEquals("Acme", s.account!!.workspace)
        assertEquals(TOKEN, store.saved)
        assertEquals(listOf("https://www.codzee.io/activate?code=WDJB-MJHT"), opened.toList())
        assertEquals(listOf(5000L, 5000L), sleeps.toList())
    }

    @Test fun `slow_down adds 5 seconds for every later poll`() = runBlocking {
        val c = controller(MemoryStore(), listOf(ApiAnswer(400, """{"error":"slow_down"}"""), ApiAnswer(400, PENDING), ApiAnswer(200, """{"token":"$TOKEN"}""")))
        c.signIn()
        c.reach<AuthState.SignedIn>()
        assertEquals(listOf(5000L, 10_000L, 10_000L), sleeps.toList())
    }

    @Test fun `expired and cancelled sign-ins stop with their own text`() = runBlocking {
        for ((error, text) in listOf("expired_token" to EXPIRED_TEXT, "access_denied" to "Sign-in was cancelled in the browser.")) {
            val store = MemoryStore()
            val c = controller(store, listOf(ApiAnswer(400, """{"error":"$error"}""")))
            c.signIn()
            assertEquals(text, c.reach<AuthState.SignedOut> { it.message != null }.message)
            assertNull(store.saved)
        }
    }

    @Test fun `network errors, 429 and 5xx are retried until the code expires`() = runBlocking {
        val c = controller(MemoryStore(), listOf(IOException("x"), ApiAnswer(429, ""), ApiAnswer(503, "")))
        c.signIn()
        assertEquals(EXPIRED_TEXT, c.reach<AuthState.SignedOut> { it.message != null }.message)
        assertEquals(600_000L, now)
    }

    @Test fun `a malformed token is refused`() = runBlocking {
        val store = MemoryStore()
        val c = controller(store, listOf(ApiAnswer(200, """{"token":"evil"}""")))
        c.signIn()
        assertTrue(c.reach<AuthState.SignedOut> { it.message != null }.message!!.contains("does not understand"))
        assertNull(store.saved)
    }

    @Test fun `a page outside Codzee is never opened`() = runBlocking {
        val c = controller(MemoryStore(), start = ApiAnswer(200, """{"deviceCode":"${"d".repeat(43)}","userCode":"WDJB-MJHT","verificationUri":"https://evil.test/a","interval":5,"expiresIn":600}"""))
        c.signIn()
        c.reach<AuthState.SignedOut> { it.message != null }
        assertTrue(opened.isEmpty())
    }

    @Test fun `cancel stops waiting, and nothing secret is in the state`() = runBlocking {
        val waiting = CompletableDeferred<Unit>()
        val c = controller(MemoryStore(), listOf(ApiAnswer(400, PENDING)), sleep = { waiting.complete(Unit); awaitCancellation() })
        c.signIn()
        val s = c.reach<AuthState.WaitingForBrowser>()
        assertEquals("WDJB-MJHT", s.userCode)
        assertFalse(s.toString().contains("ddd"))
        waiting.await()
        c.cancelSignIn()
        assertNull(c.reach<AuthState.SignedOut>().message)
    }

    @Test fun `two clicks on Sign in start one sign-in`() = runBlocking {
        val c = controller(MemoryStore(), listOf(ApiAnswer(400, PENDING)), sleep = { awaitCancellation() })
        c.signIn()
        c.signIn()
        c.reach<AuthState.WaitingForBrowser>()
        c.signIn()
        Thread.sleep(100)
        assertEquals(1, requests.count { it.url.endsWith("/device/start") })
    }

    @Test fun `cancelling straight away does not block a later sign-in`() = runBlocking {
        val c = controller(MemoryStore(), listOf(ApiAnswer(200, """{"token":"$TOKEN"}""")))
        repeat(200) { c.signIn(); c.cancelSignIn() }
        c.reach<AuthState.SignedOut>()
        c.signIn()
        assertEquals("Acme", c.reach<AuthState.SignedIn> { it.account != null }.account!!.workspace)
    }

    @Test fun `sign in right behind cancel is not ignored`() = runBlocking {
        repeat(50) {
            val c = controller(MemoryStore(), listOf(ApiAnswer(200, """{"token":"$TOKEN"}""")))
            c.signIn()
            c.cancelSignIn()
            c.signIn()
            c.reach<AuthState.SignedIn> { it.account != null }
        }
    }

    @Test fun `cancelling just as the token arrives leaves no sign-in behind`() = runBlocking {
        val saving = CompletableDeferred<Unit>()
        val release = java.util.concurrent.CountDownLatch(1)
        val store = object : TokenStore {
            @Volatile var saved: String? = null
            override fun get() = saved
            override fun set(token: String?) {
                if (token != null) { saving.complete(Unit); runCatching { release.await() } }
                saved = token
            }
        }
        val c = controller(store, listOf(ApiAnswer(200, """{"token":"$TOKEN"}""")))
        c.signIn()
        saving.await()
        c.cancelSignIn()
        release.countDown()
        c.reach<AuthState.SignedOut>()
        assertNull(store.saved)
        assertEquals("DELETE", requests.last().method)
    }

    @Test fun `a saved token loads the account at start, and none means signed out`() = runBlocking {
        val c = controller(MemoryStore(TOKEN))
        c.load()
        assertEquals(14, c.reach<AuthState.SignedIn> { it.account != null }.account!!.left)
        val none = controller(MemoryStore())
        none.load()
        assertNull(none.reach<AuthState.SignedOut>().message)
    }

    @Test fun `401 forgets the token, other failures keep it`() = runBlocking {
        val store = MemoryStore(TOKEN)
        val c = controller(store, me = ApiAnswer(401, ""))
        c.load()
        assertEquals("Not signed in to Codzee. Click Sign in.", c.reach<AuthState.SignedOut>().message)
        assertNull(store.saved)

        val kept = MemoryStore(TOKEN)
        val offline = controller(kept, me = IOException("x"))
        offline.load()
        assertTrue(offline.reach<AuthState.SignedIn> { it.error != null }.error!!.startsWith("Could not reach Codzee"))
        assertEquals(TOKEN, kept.saved)
    }

    @Test fun `a rejected token is forgotten, but never a newer one`() = runBlocking {
        val store = MemoryStore(TOKEN)
        val c = controller(store)
        c.load()
        c.reach<AuthState.SignedIn>()
        c.rejected("czed_older")
        c.refresh()
        c.reach<AuthState.SignedIn>()
        Thread.sleep(50)
        assertEquals(TOKEN, store.saved)
        c.refresh()
        c.rejected(TOKEN)
        c.refresh()
        assertTrue(c.reach<AuthState.SignedOut>().message != null)
        Thread.sleep(50)
        assertTrue(c.state.value is AuthState.SignedOut)
        assertNull(store.saved)
    }

    @Test fun `a refresh right behind sign out does not undo it`() = runBlocking {
        repeat(50) {
            val store = MemoryStore(TOKEN)
            val c = controller(store)
            c.load()
            c.signOut()
            c.refresh()
            c.refresh()
            c.reach<AuthState.SignedOut>()
            assertNull(store.saved)
        }
    }

    @Test fun `sign out ends the token on Codzee, and here even when Codzee can't be reached`() = runBlocking {
        val store = MemoryStore(TOKEN)
        val c = controller(store)
        c.signOut()
        assertNull(c.reach<AuthState.SignedOut>().message)
        assertEquals("DELETE", requests.single().method)
        assertNull(store.saved)

        val offlineStore = MemoryStore(TOKEN)
        val offline = controller(offlineStore, revoke = IOException("x"))
        offline.signOut()
        assertTrue(offline.reach<AuthState.SignedOut>().message!!.contains("Settings > Your account > Editors"))
        assertNull(offlineStore.saved)
    }
}
