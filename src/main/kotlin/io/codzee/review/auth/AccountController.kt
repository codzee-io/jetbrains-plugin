package io.codzee.review.auth

import io.codzee.review.api.Account
import io.codzee.review.api.ApiResult
import io.codzee.review.api.CodzeeApi
import io.codzee.review.api.DevicePoll
import io.codzee.review.api.DeviceStart
import io.codzee.review.api.NOT_SIGNED_IN
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext

/** What the window shows about the account. Never holds the token or the device code. */
sealed interface AuthState {
    data object Loading : AuthState
    data class SignedOut(val message: String? = null) : AuthState
    data object Starting : AuthState
    data class WaitingForBrowser(val userCode: String, val url: String) : AuthState
    data class SignedIn(val account: Account?, val error: String? = null) : AuthState
}

/** Where the token is kept. Both calls block. */
interface TokenStore {
    fun get(): String?
    fun set(token: String?)
}

private const val EXPIRED = "The sign-in code expired. Click Sign in for a new one."
private const val DENIED = "Sign-in was cancelled in the browser."
private const val SIGNED_OUT_HERE_ONLY =
    "Signed out here, but Codzee couldn't confirm it. You can end this sign-in on the website under Settings > Your account > Editors."

/** Signing in and out, one step at a time: a new step first stops the one before it. */
class AccountController(
    private val api: CodzeeApi,
    private val store: TokenStore,
    private val scope: CoroutineScope,
    private val deviceName: () -> String,
    private val openBrowser: (String) -> Unit,
    private val now: () -> Long = System::currentTimeMillis,
    private val sleep: suspend (Long) -> Unit = { delay(it) },
) {
    private val current = MutableStateFlow<AuthState>(AuthState.Loading)
    val state: StateFlow<AuthState> = current.asStateFlow()

    private val lock = Any()
    private var job: Job? = null
    private var unstoppable: Job? = null
    private var signInJob: Job? = null

    fun load(): Unit = next { loadAccount() }

    fun refresh(): Unit = synchronized(lock) { if (!signingIn()) next { loadAccount() } }

    fun signIn(): Unit = synchronized(lock) {
        if (!signingIn()) {
            next { runSignIn() }
            signInJob = job
        }
    }

    /** Also ends a sign-in whose token arrived at the last moment. */
    fun cancelSignIn(): Unit = synchronized(lock) { if (signingIn()) signOut() }

    fun signOut(): Unit = next(mustFinish = true) {
        // Finished even if another step is asked for meanwhile: a half sign-out would leave the token.
        withContext(NonCancellable) {
            val token = io { store.get() }
            val ended = token == null || io { api.revoke(token) }.let { it is ApiResult.Ok || (it as ApiResult.Failed).status == 401 }
            io { store.set(null) }
            current.value = AuthState.SignedOut(if (ended) null else SIGNED_OUT_HERE_ONLY)
        }
    }

    private fun signingIn(): Boolean = signInJob?.isActive == true

    suspend fun token(): String? = io { store.get() }

    /** Codzee no longer accepts [token]. Does nothing when another sign-in has replaced it. */
    fun rejected(token: String?): Unit = synchronized(lock) {
        if (!signingIn()) next(mustFinish = true) { if (io { store.get() } == token) forget() }
    }

    private suspend fun forget() = withContext(NonCancellable) {
        io { store.set(null) }
        current.value = AuthState.SignedOut(NOT_SIGNED_IN)
    }

    /** Stops the step before this one, unless that one [mustFinish]: every later step waits for those. */
    private fun next(mustFinish: Boolean = false, step: suspend () -> Unit) {
        synchronized(lock) {
            val before = job?.takeIf { it !== unstoppable }
            val waitFor = unstoppable
            // Now, not when the new step gets its turn: until then a cancelled sign-in would still count as one.
            before?.cancel()
            val started = scope.launch {
                before?.join()
                waitFor?.join()
                step()
            }
            job = started
            if (mustFinish) unstoppable = started
        }
    }

    private suspend fun loadAccount() {
        val token = io { store.get() }
        if (token == null) {
            // Already signed out: keep the reason that is showing.
            if (current.value !is AuthState.SignedOut) current.value = AuthState.SignedOut()
            return
        }
        when (val me = io { api.me(token) }) {
            is ApiResult.Ok -> current.value = AuthState.SignedIn(me.value)
            is ApiResult.Failed ->
                if (me.status == 401) forget()
                else current.value = AuthState.SignedIn((current.value as? AuthState.SignedIn)?.account, me.message)
        }
    }

    private suspend fun runSignIn() {
        current.value = AuthState.Starting
        val start = when (val r = io { api.deviceStart(deviceName()) }) {
            is ApiResult.Ok -> r.value
            is ApiResult.Failed -> {
                current.value = AuthState.SignedOut(r.message)
                return
            }
        }
        val url = start.verificationUriComplete ?: start.verificationUri
        current.value = AuthState.WaitingForBrowser(start.userCode, url)
        openBrowser(url)
        val refused = waitForToken(start)
        if (refused != null) current.value = AuthState.SignedOut(refused) else loadAccount()
    }

    /** Null once the token is saved, else why there is none. */
    private suspend fun waitForToken(start: DeviceStart): String? {
        val until = now() + start.expiresIn * 1000L
        var interval = start.interval * 1000L
        while (now() < until) {
            sleep(interval)
            when (val poll = io { api.deviceToken(start.deviceCode) }) {
                is DevicePoll.Token -> {
                    withContext(NonCancellable) { io { store.set(poll.token) } }
                    return null
                }
                DevicePoll.Pending, DevicePoll.Retry -> Unit
                DevicePoll.SlowDown -> interval += 5000
                DevicePoll.Expired -> return EXPIRED
                DevicePoll.Denied -> return DENIED
                is DevicePoll.Failed -> return poll.message
            }
        }
        return EXPIRED
    }

    private suspend fun <T> io(block: () -> T): T = runInterruptible(Dispatchers.IO, block)
}
