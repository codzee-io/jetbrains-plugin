package io.codzee.review.review

import io.codzee.review.api.ApiResult
import io.codzee.review.api.CodzeeApi
import io.codzee.review.api.Finding
import io.codzee.review.api.ReviewResult
import io.codzee.review.api.ReviewStatus
import io.codzee.review.api.Scope
import io.codzee.review.api.requestJson
import io.codzee.review.api.resetDay
import io.codzee.review.auth.AccountController
import io.codzee.review.auth.AuthState
import io.codzee.review.git.ChangeCollector
import io.codzee.review.git.Collected
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import java.nio.file.Path

/**
 * A finished review. [sent] is the text that was sent for each file (null for a deleted one). It is kept in
 * memory only, so it is empty for a review loaded again after a restart; [sentHashes] is always there.
 */
class Review(
    val id: String,
    val root: Path,
    val findings: List<Finding>,
    val sentHashes: Map<String, String?>,
    val sent: Map<String, String?>,
    val leftOut: List<String>,
)

/** All that is saved about a review: no code, no diff, no findings. [files] has a hash for each file sent. */
data class SavedReview(val id: String, val requestHash: String, val scope: Scope, val time: Long, val files: Map<String, String?>)

/** What is remembered between IDE sessions. */
interface ReviewMemory {
    /** Whether the developer agreed to send their changes. Asked again after signing out. */
    var consented: Boolean
    fun last(root: Path): SavedReview?
    fun save(root: Path, review: SavedReview)
    fun forget()
    fun scope(root: Path): Scope
    fun setScope(root: Path, scope: Scope)
}

data class ReviewState(
    val trusted: Boolean = true,
    /** False until the project's repositories have been looked for. */
    val looked: Boolean = false,
    val repos: List<Path> = emptyList(),
    val repo: Path? = null,
    val scope: Scope = Scope.ALL,
    /** For each scope, null when there is something to review, else why not. Null while not known. */
    val scopes: Map<Scope, String?>? = null,
    /** What is happening now, or null when nothing is. */
    val progress: String? = null,
    val canStop: Boolean = false,
    val error: String? = null,
    /** The repository isn't connected to Codzee yet: offer the website. */
    val connect: Boolean = false,
    val note: String? = null,
    val review: Review? = null,
)

private const val POLL_MS = 5_000L
private const val RATE_LIMITED_EXTRA_MS = 10_000L
private const val WAIT_LIMIT_MS = 20 * 60_000L
private const val MAX_NETWORK_ERRORS = 6

private const val NO_REPOSITORY = "Open a project that is a git repository, then try again."
private const val NOT_CONFIRMED = "Codzee didn't confirm the review. Check your reviews left before you try again."
private const val ALREADY_REVIEWED = "No review was used: these changes were already reviewed."
private const val STOPPED = "Stopped waiting. Codzee is still reviewing: review the same changes again to get this result without using another review."
private const val TOO_LONG = "The review is taking longer than expected. Try again in a few minutes."
private const val REVIEW_FAILED = "Codzee couldn't finish this review. Try again."
private const val UNEXPECTED = "Something went wrong while reviewing. Try again."
private const val COLLECTING = "Collecting your changes..."
private const val SENDING = "Sending your changes to Codzee..."
private const val REVIEWING = "Codzee is reviewing your changes. This usually takes a few minutes."
private const val NOT_CONNECTED = "Connect this repository to Codzee first"

/** Reviews for one project, one at a time. Only [review] can start one. */
class ReviewController(
    private val api: CodzeeApi,
    private val account: AccountController,
    private val collector: ChangeCollector,
    private val memory: ReviewMemory,
    private val scope: CoroutineScope,
    /** Where to look for repositories: the active file's folder first, then the project's. */
    private val folders: suspend () -> List<Path>,
    private val trusted: () -> Boolean,
    /** Saves open files, since git reads them from disk. */
    private val prepare: suspend () -> Unit,
    private val confirm: suspend () -> Boolean,
    private val now: () -> Long = System::currentTimeMillis,
    private val sleep: suspend (Long) -> Unit = { delay(it) },
) {
    private val current = MutableStateFlow(ReviewState())
    val state: StateFlow<ReviewState> = current.asStateFlow()

    private val lock = Any()
    private var busy = false
    private var job: Job? = null
    private var looking: Job? = null
    @Volatile private var chosen: Path? = null

    /** Repositories whose last review was loaded or replaced in this session. */
    private val restored = mutableSetOf<Path>()

    init {
        scope.launch {
            account.state.collect { s ->
                when (s) {
                    is AuthState.SignedOut -> clear()
                    is AuthState.SignedIn -> if (!current.value.looked) refresh()
                    else -> Unit
                }
            }
        }
    }

    /** Looks again for repositories and changes. */
    fun refresh() {
        synchronized(lock) {
            looking?.cancel()
            looking = scope.launch { look() }
        }
    }

    fun chooseRepo(root: Path) {
        chosen = root
        current.update { it.copy(repo = root, scope = memory.scope(root), scopes = null) }
        refresh()
    }

    fun chooseScope(choice: Scope) {
        val root = current.value.repo ?: return
        memory.setScope(root, choice)
        current.update { it.copy(scope = choice) }
    }

    fun review() = work(COLLECTING) { runReview() }

    /** Codzee can't cancel a review, so this only stops waiting for it. */
    fun stopWaiting() = synchronized(lock) {
        if (busy && current.value.canStop) {
            current.update { it.copy(note = STOPPED) }
            job?.cancel()
        }
    }

    private fun work(progress: String, block: suspend () -> Unit) {
        synchronized(lock) {
            if (busy) return
            busy = true
            current.update { it.copy(progress = progress, canStop = false, error = null, connect = false, note = null) }
            job = scope.launch {
                try {
                    block()
                } catch (e: Exception) {
                    currentCoroutineContext().ensureActive()
                    // The error itself is dropped: its text could quote code.
                    fail(UNEXPECTED)
                }
            }.also { started ->
                // Runs however the work ends, even when it is cancelled before it begins.
                started.invokeOnCompletion {
                    synchronized(lock) {
                        busy = false
                        current.update { it.copy(progress = null, canStop = false) }
                    }
                }
            }
        }
    }

    private fun clear() {
        synchronized(lock) {
            job?.cancel()
            restored.clear()
            memory.forget()
            current.update { it.copy(review = null, note = null, error = null, connect = false) }
        }
    }

    private fun fail(message: String, connect: Boolean = false) = current.update { it.copy(error = message, connect = connect) }

    private suspend fun look() {
        val root = findRepo() ?: return
        val scopes = io { collector.scopes(root) }
        current.update { if (it.repo == root) it.copy(scopes = scopes) else it }
        restore(root)
    }

    private suspend fun findRepo(): Path? {
        if (!trusted()) {
            current.update { it.copy(trusted = false, looked = true, repos = emptyList(), repo = null, scopes = null) }
            return null
        }
        val folders = folders()
        val repos = io { folders.mapNotNull(collector::root).distinct() }
        val root = chosen?.takeIf { it in repos } ?: repos.firstOrNull()
        current.update {
            it.copy(
                trusted = true, looked = true, repos = repos, repo = root,
                scope = root?.let(memory::scope) ?: Scope.ALL,
                scopes = if (it.repo == root) it.scopes else null,
            )
        }
        return root
    }

    /** After an IDE restart, shows the last review again, or goes on waiting for it. Uses no review. */
    private suspend fun restore(root: Path) {
        val saved = memory.last(root) ?: return
        if (current.value.progress != null || current.value.review?.root == root) return
        val token = account.token() ?: return
        if (!synchronized(lock) { restored.add(root) }) return
        val found = io { api.getReview(token, saved.id) } as? ApiResult.Ok ?: return
        when (found.value.status) {
            ReviewStatus.DONE -> synchronized(lock) { if (!busy) show(root, saved, found.value, emptyMap(), emptyList()) }
            ReviewStatus.RUNNING -> work(REVIEWING) { wait(root, token, saved, emptyMap(), emptyList()) }
            ReviewStatus.FAILED -> Unit
        }
    }

    private suspend fun runReview() {
        val root = findRepo()
        if (root == null) {
            if (current.value.trusted) fail(NO_REPOSITORY)
            return
        }
        val token = account.token() ?: return account.rejected(null)
        if (!memory.consented) {
            if (!confirm()) return
            memory.consented = true
        }
        prepare()
        val changes = when (val c = io { collector.collect(root, memory.scope(root)) }) {
            is Collected.Changes -> c
            is Collected.Refused -> return fail(c.reason)
        }
        val hash = sha256(requestJson(changes.input))
        val sent = changes.input.files.associate { it.path to it.content }
        synchronized(lock) { restored.add(root) }

        val earlier = memory.last(root)?.takeIf { it.requestHash == hash }
        if (earlier != null) {
            when (val r = io { api.getReview(token, earlier.id) }) {
                is ApiResult.Ok -> when (r.value.status) {
                    ReviewStatus.DONE -> {
                        show(root, earlier, r.value, sent, changes.leftOut)
                        current.update { it.copy(note = ALREADY_REVIEWED) }
                        return
                    }
                    ReviewStatus.RUNNING -> return wait(root, token, earlier, sent, changes.leftOut)
                    ReviewStatus.FAILED -> Unit
                }
                // Codzee keeps a review for a limited time. For any other error, starting again could use a review for nothing.
                is ApiResult.Failed -> if (r.status != 404) return refused(r, token)
            }
        }

        when (val me = io { api.me(token) }) {
            is ApiResult.Failed -> return refused(me, token)
            is ApiResult.Ok -> if (me.value.left <= 0) {
                return fail("No editor reviews left." + (resetDay(me.value.resetsAt)?.let { " Resets $it." } ?: ""))
            }
        }

        current.update { it.copy(progress = SENDING) }
        currentCoroutineContext().ensureActive()
        // Once sent, the review's ID is always saved, even if the project closes meanwhile: it has used a review.
        val saved = withContext(NonCancellable) {
            when (val r = io { api.startReview(token, changes.input) }) {
                is ApiResult.Failed -> {
                    // Codzee may have started it, so this is never sent a second time.
                    if (r.status == 0 || r.status in 200..299 || r.status >= 500) fail(NOT_CONFIRMED).also { account.refresh() } else refused(r, token)
                    null
                }
                is ApiResult.Ok -> SavedReview(r.value, hash, changes.input.scope, now(), sent.mapValues { (_, text) -> text?.let(::contentHash) })
                    .also { memory.save(root, it) }
            }
        } ?: return
        wait(root, token, saved, sent, changes.leftOut)
        account.refresh()
    }

    private fun refused(r: ApiResult.Failed, token: String) {
        if (r.status == 401) account.rejected(token) else fail(r.message, connect = r.status == 404 && r.message.startsWith(NOT_CONNECTED))
    }

    private suspend fun wait(root: Path, token: String, saved: SavedReview, sent: Map<String, String?>, leftOut: List<String>) {
        current.update { it.copy(progress = REVIEWING, canStop = true) }
        val started = now()
        var networkErrors = 0
        while (now() - started < WAIT_LIMIT_MS) {
            sleep(POLL_MS)
            when (val r = io { api.getReview(token, saved.id) }) {
                is ApiResult.Ok -> {
                    networkErrors = 0
                    when (r.value.status) {
                        ReviewStatus.DONE -> return show(root, saved, r.value, sent, leftOut)
                        ReviewStatus.FAILED -> return fail(r.value.message ?: REVIEW_FAILED)
                        ReviewStatus.RUNNING -> Unit
                    }
                }
                is ApiResult.Failed -> when {
                    r.status == 429 -> sleep(RATE_LIMITED_EXTRA_MS)
                    r.status == 0 && ++networkErrors < MAX_NETWORK_ERRORS -> Unit
                    else -> return refused(r, token)
                }
            }
        }
        fail(TOO_LONG)
    }

    private fun show(root: Path, saved: SavedReview, result: ReviewResult, sent: Map<String, String?>, leftOut: List<String>) =
        current.update { it.copy(review = Review(saved.id, root, result.findings, saved.files, sent, leftOut)) }

    private suspend fun <T> io(block: () -> T): T = runInterruptible(Dispatchers.IO, block)
}
