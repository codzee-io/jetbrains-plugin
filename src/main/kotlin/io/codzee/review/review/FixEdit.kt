package io.codzee.review.review

import io.codzee.review.api.Finding

/** Replaces the text from [start] to [end] (offsets) with [newText]. */
data class FixEdit(val start: Int, val end: Int, val newText: String)

/**
 * The edit that applies a finding's suggestion to [text]. Null when there is no suggestion, when nothing was
 * sent for the file, or when the lines no longer read as they did in [sent]. Keeps the text's line endings.
 */
fun fixEdit(text: String, f: Finding, sent: String?): FixEdit? {
    val suggestion = f.suggestion ?: return null
    val range = f.range() ?: return null
    val now = linesOf(text)
    val was = linesOf(sent ?: return null)
    if (range.last > now.size || range.last > was.size) return null
    if (range.any { now[it - 1] != was[it - 1] }) return null

    // The first line starts after a BOM, which stays where it is.
    val starts = mutableListOf(if (text.startsWith('\uFEFF')) 1 else 0)
    text.forEachIndexed { i, c -> if (c == '\n') starts += i + 1 }
    val start = starts[range.first - 1]
    val end = starts.getOrElse(range.last) { text.length }
    if (suggestion.isEmpty()) return FixEdit(start, end, "")
    val eol = if ("\r\n" in text) "\r\n" else "\n"
    val body = normalise(suggestion.removeSuffix("\n")).replace("\n", eol)
    return FixEdit(start, end, if (end > start && text[end - 1] == '\n') body + eol else body)
}

fun applyFix(text: String, f: Finding, sent: String?): String? =
    fixEdit(text, f, sent)?.let { text.replaceRange(it.start, it.end, it.newText) }
