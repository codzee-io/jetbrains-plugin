package io.codzee.review.review

// Findings are Markdown written for pull request comments, and untrusted. They are parsed to plain text, never
// rendered: code is taken out first so nothing inside it changes, then marks are removed, then the code goes
// back. The input is cut first and every pattern is bounded, so very large text stays fast.

private const val MAX_INPUT = 20_000
private const val NO_DESCRIPTION = "(no description)"
private val LINES = setOf(RegexOption.MULTILINE, RegexOption.UNIX_LINES)
private val HELD = Regex("\u0000(\\d+)\u0000")
private val CODE_ONLY = Regex("^\u0000\\d+\u0000$")
private val FENCE = Regex("""^[ \t]*(`{3,}|~{3,})[^\n]*\n([\s\S]*?)(?:\n[ \t]*\1[ \t]*$|(?![\s\S]))""", LINES)
private val CODE = Regex("`([^`\n]+)`")
private val HEADING = Regex("""^[ \t]*#{1,6}[ \t]+""", LINES)
private val LINK = Regex("""\[([^\]\[\n]*)]\([^()\s]*\)""")
private val BOLD = Regex("""(\*\*|__)(?=\S)((?:(?!\1)[^\n]|\n(?!\n)){1,500}?)\1""")
private val ITALIC = Regex("(^|[\\s(\u0000])[*_](?=[^\\s*_])([^*_\n]{1,500}?)[*_](?=[\\s).,;:!?\u0000]|$)", LINES)
private val PARAGRAPHS = Regex("""\n(?:[ \t]*\n)+""")
private val LIST_ITEM = Regex("""^[ \t]*(?:[-*+]|\d{1,3}[.)])[ \t]+""")
private val BOLD_LEAD = Regex("""^(\*\*|__)(.{1,500}?)\1[ \t]*[\s\S]*$""")

private class Masked(val text: String, val codes: List<String>) {
    fun unmask(part: String) = HELD.replace(part) { codes.getOrElse(it.groupValues[1].toIntOrNull() ?: -1) { "" } }
}

private fun mask(md: String): Masked {
    val codes = mutableListOf<String>()
    fun hold(code: String): String { codes += code; return "\u0000${codes.size - 1}\u0000" }
    var text = md.take(MAX_INPUT).replace("\r\n", "\n").replace('\r', '\n').replace("\u0000", "")
    text = FENCE.replace(text) { hold(it.groupValues[2].trimEnd('\n')) }
    text = CODE.replace(text) { hold(it.groupValues[1]) }
    return Masked(text, codes)
}

private fun stripMarks(text: String): String = text
    .replace(HEADING, "").replace(LINK, "$1").replace(BOLD, "$2").replace(ITALIC, "$1$2")

/** Markdown as plain text: the marks go, words and code stay exactly as written. */
fun plainMarkdown(md: String): String {
    val m = mask(md)
    return m.unmask(stripMarks(m.text)).replace(Regex("\n{3,}"), "\n\n").trim()
}

/** A finding's title: its bold lead, or else its first paragraph, as plain text. */
fun findingTitle(body: String): String {
    val m = mask(body)
    val paragraphs = m.text.split(PARAGRAPHS).map { it.trim() }.filter { it.isNotEmpty() }
    val first = paragraphs.firstOrNull() ?: return NO_DESCRIPTION
    val lead = paragraphs.firstOrNull { !CODE_ONLY.matches(it) }
        ?: return m.unmask(first).lines().firstOrNull { it.isNotBlank() }?.trim()?.take(200) ?: NO_DESCRIPTION
    val line = when {
        HEADING.matchesAt(lead, 0) -> lead.substringBefore('\n').replace(HEADING, "")
        LIST_ITEM.containsMatchIn(lead) -> lead.substringBefore('\n').replace(LIST_ITEM, "")
        else -> lead.replace(Regex("[ \t]*\n[ \t]*"), " ").trim()
    }
    val title = BOLD_LEAD.find(line)?.groupValues?.get(2)?.trim()?.takeIf { it.isNotEmpty() } ?: line
    return m.unmask(stripMarks(title)).trim().ifEmpty { NO_DESCRIPTION }.take(200)
}
