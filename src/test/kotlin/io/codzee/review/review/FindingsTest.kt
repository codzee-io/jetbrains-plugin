package io.codzee.review.review

import io.codzee.review.api.Finding
import io.codzee.review.api.Severity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

private const val A = "one\ntwo\nthree\nfour\n"
private const val BOM = "\uFEFF"

private fun finding(
    file: String = "src/a.ts", line: Int = 2, startLine: Int? = null, severity: Severity = Severity.MAJOR,
    body: String = "**Off by one**\n\nThe loop skips the last item.", suggestion: String? = null,
) = Finding(file, line, startLine, severity, "bug", body, suggestion)

class FindingsTest {
    private fun place(findings: List<Finding>, sent: Map<String, String?>, current: Map<String, String?> = sent) =
        placeFindings(findings, sent.mapValues { it.value?.let(::contentHash) }, current)

    @Test fun `lines are 0-based, from startLine to line`() {
        val (single, range) = place(listOf(finding(line = 2), finding(line = 3, startLine = 1)), mapOf("src/a.ts" to A))
        assertEquals(listOf(1, 1), listOf(single.startLine, single.endLine))
        assertEquals(listOf(0, 2), listOf(range.startLine, range.endLine))
        assertFalse(single.outOfDate)
    }

    @Test fun `out of date when the file changed, is gone, wasn't sent, or is too short`() {
        val sent = mapOf("src/a.ts" to A, "gone.ts" to "x\n", "deleted.ts" to null)
        assertTrue(place(listOf(finding()), sent, mapOf("src/a.ts" to "zero\n$A")).single().outOfDate)
        val current = mapOf("src/a.ts" to A, "deleted.ts" to null, "unsent.ts" to "y\n")
        val placed = place(listOf(finding("gone.ts", 1), finding("deleted.ts", 1), finding("unsent.ts", 1), finding(line = 99), finding(line = 2, startLine = 3)), sent, current)
        assertTrue(placed.all { it.outOfDate })
    }

    @Test fun `line endings and a BOM don't make a file out of date`() {
        for ((sent, now) in listOf(A to A.replace("\n", "\r\n"), BOM + A to A, A to BOM + A))
            assertFalse(place(listOf(finding()), mapOf("src/a.ts" to sent), mapOf("src/a.ts" to now)).single().outOfDate)
    }

    @Test fun `applyFix replaces the lines`() {
        assertEquals("one\nTWO\nthree\nfour\n", applyFix(A, finding(suggestion = "TWO"), A))
        assertEquals("one\na\nb\nc\nfour\n", applyFix(A, finding(startLine = 2, line = 3, suggestion = "a\nb\nc"), A))
        assertEquals("x\nfour\n", applyFix(A, finding(startLine = 1, line = 3, suggestion = "x"), A))
        assertEquals("one\nTWO\nthree\nfour\n", applyFix(A, finding(suggestion = "TWO\n"), A))
        assertEquals("one\nthree\nfour\n", applyFix(A, finding(suggestion = ""), A))
        assertEquals("one\nTWO\nthree\nfour\nfive\n", applyFix("one\ntwo\nthree\nfour\nfive\n", finding(suggestion = "TWO"), A))
        assertEquals(FixEdit(4, 8, "TWO\n"), fixEdit(A, finding(suggestion = "TWO"), A))
    }

    @Test fun `applyFix keeps line endings and a last line without a newline`() {
        assertEquals("one\r\na\r\nb\r\nthree", applyFix("one\r\ntwo\r\nthree", finding(suggestion = "a\nb"), "one\ntwo\nthree"))
        assertEquals("one\r\ntwo\r\nTHREE", applyFix("one\r\ntwo\r\nthree", finding(line = 3, suggestion = "THREE"), "one\r\ntwo\r\nthree"))
    }

    @Test fun `applyFix refuses without a suggestion, when the lines changed, or for a bad range`() {
        val f = finding(startLine = 2, line = 3, suggestion = "x")
        assertNull(applyFix(A, finding(), A))
        assertNull(applyFix("one\nTWO edited\nthree\nfour\n", f, A))
        assertNull(applyFix("one\n", f, A))
        assertNull(applyFix(A, f, null))
        assertNull(applyFix(A, finding(startLine = 3, line = 2, suggestion = "x"), A))
        assertNull(applyFix(A, finding(line = 0, suggestion = "x"), A))
    }

    @Test fun `applyFix works with a BOM on either side`() {
        assertEquals("ONE\ntwo\nthree\nfour\n", applyFix(A, finding(line = 1, suggestion = "ONE"), BOM + A))
        assertEquals("${BOM}ONE\ntwo\nthree\nfour\n", applyFix(BOM + A, finding(line = 1, suggestion = "ONE"), A))
    }

    @Test fun `titles`() {
        val cases = mapOf(
            "**Off by one**\n\nmore" to "Off by one",
            "\n\n## Heading here  \nrest" to "Heading here",
            "" to "(no description)",
            "**total() always throws on last iteration.** total() loops with `i <= items.length`" to "total() always throws on last iteration.",
            "Plain `x` first line\nmore" to "Plain x first line more",
            "**Calls `handlers[0](req)` twice.** more" to "Calls handlers[0](req) twice.",
            "```ts\nconst a = 1;\n```\n\n**Off by one.** The loop overruns." to "Off by one.",
            "```ts\nconst a = 1;\n```" to "const a = 1;",
            "- Bug: item one\n- item two" to "Bug: item one",
            "1. **First** thing\n2. second" to "First",
        )
        for ((body, title) in cases) assertEquals(title, findingTitle(body))
        assertEquals(200, findingTitle("x".repeat(500)).length)
    }

    @Test fun `plainMarkdown drops the marks and keeps the words and code`() {
        val cases = mapOf(
            "## Head\n**Bold** and `code` and _it_ and [link](https://x.y)\n\n```js\nlet a = 1;\n```" to "Head\nBold and code and it and link\n\nlet a = 1;",
            "a * b * c and snake_case_name" to "a * b * c and snake_case_name",
            "`__init__` is called twice" to "__init__ is called twice",
            "Use `x ** 2`" to "Use x ** 2",
            "Calls `handlers[0](req)`" to "Calls handlers[0](req)",
            "Refactors **`auth.ts`** and adds tests." to "Refactors auth.ts and adds tests.",
            "```ts\nconst a = 1;\n```\n\nThen this." to "const a = 1;\n\nThen this.",
            "**Off by\none** here" to "Off by\none here",
            "Costs `\$1` here" to "Costs \$1 here",
            "Bad name.\n\n**Why minor:** it still works." to "Bad name.\n\nWhy minor: it still works.",
        )
        for ((md, plain) in cases) assertEquals(plain, plainMarkdown(md))
    }

    @Test fun `very large text is handled quickly`() {
        val big = "[".repeat(100_000) + " " + "x\n ".repeat(50_000) + "**".repeat(20_000)
        val start = System.nanoTime()
        plainMarkdown(big); findingTitle(big); plainMarkdown("**".repeat(10_000)); plainMarkdown("**" + "a\n".repeat(9_000))
        assertTrue((System.nanoTime() - start) / 1_000_000 < 1000)
    }

    @Test fun `files by name, then severity, then line`() {
        val groups = groupFindings(listOf(finding("b.ts", 1, severity = Severity.MINOR), finding("a.ts", 5, severity = Severity.MINOR), finding("a.ts", 9, severity = Severity.CRITICAL), finding("a.ts", 2, severity = Severity.MINOR)))
        assertEquals(listOf("a.ts" to listOf(2, 3, 1), "b.ts" to listOf(0)), groups)
    }

    @Test fun `only plain paths inside the repository are accepted`() {
        assertEquals(listOf("src", "a.ts"), safeRelativePath("src/a.ts"))
        assertEquals(listOf("a b", "c.ts"), safeRelativePath("a b/c.ts"))
        for (bad in listOf("../x", "a/../../x", "/etc/passwd", "C:/x", "C:\\x", "a\\..\\..\\x", "", "a//b", "./a", "a/\u0000b", "a/b\\c", "a".repeat(501))) assertNull(bad, safeRelativePath(bad))
    }
}
