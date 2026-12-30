package io.codzee.review.ui

import com.intellij.openapi.editor.colors.CodeInsightColors
import com.intellij.openapi.editor.impl.DocumentMarkupModel
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import io.codzee.review.api.Finding
import io.codzee.review.api.Severity
import io.codzee.review.review.PlacedFinding

class FindingHighlightsTest : BasePlatformTestCase() {
    private fun markup() = DocumentMarkupModel.forDocument(myFixture.editor.document, project, true).allHighlighters
        .filter { (it.gutterIconRenderer?.accessibleName ?: "").startsWith("Codzee") }

    private fun mark(severity: Severity, start: Int, end: Int, message: String = "m") = FindingHighlights.Mark(
        myFixture.editor.document, Finding("a.txt", end + 1, start + 1, severity, "bug", message, null), PlacedFinding(0, start, end, message, false),
    )

    fun `test the lines are highlighted by severity, from the code to the end of the last line`() {
        myFixture.configureByText("a.txt", "one\n    two\nthree\n")
        val highlights = FindingHighlights(project)
        highlights.show(listOf(mark(Severity.CRITICAL, 1, 2), mark(Severity.MAJOR, 0, 0), mark(Severity.MINOR, 2, 2), mark(Severity.MINOR, 99, 99)))
        val shown = markup().sortedBy { it.startOffset }
        assertEquals(listOf("one", "two\nthree", "three"), shown.map { myFixture.editor.document.text.substring(it.startOffset, it.endOffset) })
        assertEquals(
            listOf(CodeInsightColors.WARNINGS_ATTRIBUTES, CodeInsightColors.ERRORS_ATTRIBUTES, CodeInsightColors.WEAK_WARNING_ATTRIBUTES),
            shown.map { it.textAttributesKey },
        )
        highlights.show(listOf(mark(Severity.MINOR, 0, 0)))
        assertSize(1, markup())
        highlights.clear()
        assertEmpty(markup())
    }

    fun `test a tooltip shows the text with every tag escaped`() {
        myFixture.configureByText("a.txt", "one\n")
        FindingHighlights(project).show(listOf(mark(Severity.MAJOR, 0, 0, "<img src=x> & \"y\"\nnext")))
        val tooltip = markup().single().gutterIconRenderer!!.tooltipText!!
        assertEquals("<html>Codzee (Major): &lt;img src=x&gt; &amp; &quot;y&quot;<br>next</html>", tooltip)
    }
}
