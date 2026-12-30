package io.codzee.review.api

enum class Scope {
    ALL, COMMITTED, UNCOMMITTED;

    val wire: String get() = name.lowercase()
}

enum class Severity {
    CRITICAL, MAJOR, MINOR;

    companion object {
        fun of(wire: String?): Severity? = entries.firstOrNull { it.name.lowercase() == wire }
    }
}

/** Lines are 1-based. Everything in a finding is untrusted text. */
data class Finding(
    val file: String,
    val line: Int,
    val startLine: Int?,
    val severity: Severity,
    val category: String,
    val body: String,
    val suggestion: String?,
)

/** [content] is null for a deleted file. */
class SentFile(val path: String, val content: String?)

/** The request for a review. Not a data class: its code must never end up in a log through toString. */
class ReviewInput(
    val remotes: List<String>,
    val scope: Scope,
    val baseSha: String,
    val diff: String,
    val files: List<SentFile>,
)

data class Account(val workspace: String, val login: String, val limit: Int, val used: Int, val left: Int, val resetsAt: String)

/** Not a data class: the device code is a secret. */
class DeviceStart(
    val deviceCode: String,
    val userCode: String,
    val verificationUri: String,
    val verificationUriComplete: String?,
    val interval: Int,
    val expiresIn: Int,
)

sealed interface DevicePoll {
    class Token(val token: String) : DevicePoll
    data object Pending : DevicePoll
    data object SlowDown : DevicePoll
    data object Expired : DevicePoll
    data object Denied : DevicePoll
    data object Retry : DevicePoll
    data class Failed(val message: String) : DevicePoll
}

enum class ReviewStatus { RUNNING, DONE, FAILED }

data class ReviewResult(val status: ReviewStatus, val summary: String?, val message: String?, val findings: List<Finding>)

sealed interface ApiResult<out T> {
    class Ok<out T>(val value: T) : ApiResult<T>

    /** [status] is 0 when Codzee couldn't be reached. [message] is fit to show as it is. */
    data class Failed(val status: Int, val message: String) : ApiResult<Nothing>
}
