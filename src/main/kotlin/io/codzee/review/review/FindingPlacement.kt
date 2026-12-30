package io.codzee.review.review

import io.codzee.review.api.Finding
import java.security.MessageDigest

const val OUT_OF_DATE = "May be out of date: the file changed since this review"

private const val BOM = '\uFEFF'
private const val MAX_MESSAGE = 2000

/** Lines are 0-based and inclusive. [index] is the finding's position in the review. */
data class PlacedFinding(val index: Int, val startLine: Int, val endLine: Int, val message: String, val outOfDate: Boolean)

/** Text without a BOM and with \n line endings: an IDE document has neither, whatever the file has. */
internal fun normalise(text: String): String = text.removePrefix(BOM.toString()).replace("\r\n", "\n")

fun sha256(text: String): String =
    MessageDigest.getInstance("SHA-256").digest(text.toByteArray()).joinToString("") { "%02x".format(it) }

/** Recognises a file's text again without keeping the text. */
fun contentHash(text: String): String = sha256(normalise(text))

internal fun linesOf(raw: String): List<String> {
    val text = normalise(raw)
    if (text.isEmpty()) return emptyList()
    return text.removeSuffix("\n").split("\n")
}

/** The 1-based lines a finding covers, or null when they make no sense. */
internal fun Finding.range(): IntRange? {
    val first = startLine ?: line
    return if (first in 1..line) first..line else null
}

/**
 * Where each finding goes. [sentHashes] has the contentHash of what was sent for each file (null for a deleted
 * one) and [current] the text there is now. A finding is out of date when its file isn't the text that was sent.
 */
fun placeFindings(findings: List<Finding>, sentHashes: Map<String, String?>, current: Map<String, String?>): List<PlacedFinding> {
    val same = current.filter { (file, now) -> now != null && sentHashes[file] == contentHash(now) }.mapValues { linesOf(it.value!!).size }
    return findings.mapIndexed { index, f ->
        val range = f.range()
        val lines = same[f.file]
        PlacedFinding(
            index = index,
            startLine = (range?.first ?: f.line).coerceAtLeast(1) - 1,
            endLine = f.line.coerceAtLeast(1) - 1,
            message = plainMarkdown(f.body).take(MAX_MESSAGE).ifEmpty { findingTitle(f.body) },
            outOfDate = range == null || lines == null || range.last > lines,
        )
    }
}

/** Finding numbers for each file: files by name, then the most severe first, then by line. */
fun groupFindings(findings: List<Finding>): List<Pair<String, List<Int>>> = findings.indices.groupBy { findings[it].file }.toSortedMap()
    .map { (file, items) -> file to items.sortedWith(compareBy({ findings[it].severity }, { findings[it].line })) }

/**
 * A finding's file as path parts under the repository root, or null when it could point outside it.
 * Paths in findings are untrusted: only plain relative paths with forward slashes are accepted.
 */
fun safeRelativePath(path: String): List<String>? {
    if (path.isEmpty() || path.length > 500 || '\\' in path || '\u0000' in path || Regex("^[A-Za-z]:").containsMatchIn(path)) return null
    return path.split('/').takeIf { parts -> parts.none { it.isEmpty() || it == "." || it == ".." } }
}
