package io.codzee.review.api

import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.Locale

const val NOT_SIGNED_IN = "Not signed in to Codzee. Click Sign in."
internal const val UNREACHABLE = "Could not reach Codzee. Check your connection and try again."
internal const val BAD_ANSWER = "Codzee sent an answer this version of the plugin does not understand. Update the plugin and try again."
private const val MAX_MESSAGE = 500

private val OTHER_EDITOR = Regex("""\b(?:VS ?Code|Visual Studio|Codex|Claude|Cursor|Windsurf)\b""", RegexOption.IGNORE_CASE)

/** What to show for a failed request. [serverMessage] is used only where it says something the plugin can't know. */
fun errorMessage(status: Int, serverMessage: String?): String {
    val generic = "Codzee answered with an error ($status). Try again, or update the plugin."
    val message = serverMessage?.trim()?.takeIf { it.isNotEmpty() }
    val theirs = message?.let { if (OTHER_EDITOR.containsMatchIn(it)) generic else it.take(MAX_MESSAGE) }
    return when {
        status == 0 -> UNREACHABLE
        status == 401 -> NOT_SIGNED_IN
        status == 413 -> "These changes are too large to send for review. Review fewer files at a time."
        status == 429 -> theirs ?: "Too many requests. Wait a minute and try again."
        status >= 500 -> "Codzee is not available right now. Try again in a few minutes."
        status in setOf(402, 403, 404, 409) -> theirs ?: generic
        else -> generic
    }
}

private val DAY = DateTimeFormatter.ofPattern("d MMMM", Locale.ENGLISH).withZone(ZoneOffset.UTC)

/** "1 January": the UTC date the reviews reset, or null for a date that can't be read. */
fun resetDay(resetsAt: String): String? = runCatching { DAY.format(Instant.parse(resetsAt)) }.getOrNull()

/** "14 of 20 editor reviews left this month, resets 1 January". */
fun allowanceLine(a: Account): String =
    "${a.left} of ${a.limit} editor reviews left this month" + (resetDay(a.resetsAt)?.let { ", resets $it" } ?: "")
