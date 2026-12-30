package io.codzee.review.ui

import com.intellij.icons.AllIcons
import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.editor.Document
import com.intellij.openapi.editor.colors.CodeInsightColors
import com.intellij.openapi.editor.colors.TextAttributesKey
import com.intellij.openapi.editor.impl.DocumentMarkupModel
import com.intellij.openapi.editor.markup.GutterIconRenderer
import com.intellij.openapi.editor.markup.HighlighterLayer
import com.intellij.openapi.editor.markup.HighlighterTargetArea
import com.intellij.openapi.editor.markup.RangeHighlighter
import com.intellij.openapi.project.DumbAware
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.text.StringUtil
import com.intellij.openapi.wm.ToolWindowManager
import io.codzee.review.api.Finding
import io.codzee.review.api.Severity
import io.codzee.review.review.PlacedFinding
import javax.swing.Icon

val Severity.label: String get() = name.lowercase().replaceFirstChar { it.uppercase() }

val Severity.icon: Icon get() = when (this) {
    Severity.CRITICAL -> AllIcons.General.Error
    Severity.MAJOR -> AllIcons.General.Warning
    Severity.MINOR -> AllIcons.General.Information
}

private val Severity.colours: TextAttributesKey get() = when (this) {
    Severity.CRITICAL -> CodeInsightColors.ERRORS_ATTRIBUTES
    Severity.MAJOR -> CodeInsightColors.WARNINGS_ATTRIBUTES
    Severity.MINOR -> CodeInsightColors.WEAK_WARNING_ATTRIBUTES
}

/** Findings shown on their lines in the editor, in any kind of file. Use on the UI thread. */
class FindingHighlights(private val project: Project) {
    class Mark(val document: Document, val finding: Finding, val placed: PlacedFinding)

    private val shown = mutableListOf<RangeHighlighter>()

    /** Replaces what is shown now. */
    fun show(marks: List<Mark>) {
        clear()
        for (mark in marks) {
            val document = mark.document
            if (mark.placed.endLine >= document.lineCount) continue
            val lineStart = document.getLineStartOffset(mark.placed.startLine)
            val end = document.getLineEndOffset(mark.placed.endLine)
            // Starts at the code, not at its indentation.
            val start = (lineStart until end).firstOrNull { !document.charsSequence[it].isWhitespace() } ?: lineStart
            val severity = mark.finding.severity
            shown += DocumentMarkupModel.forDocument(document, project, true).addRangeHighlighter(
                severity.colours, start, end, HighlighterLayer.WARNING - severity.ordinal, HighlighterTargetArea.EXACT_RANGE,
            ).apply {
                val tooltip = tooltip(mark.finding, mark.placed)
                errorStripeTooltip = tooltip
                gutterIconRenderer = FindingGutterIcon(severity, tooltip, mark.placed)
            }
        }
    }

    fun clear() {
        shown.forEach { it.dispose() }
        shown.clear()
    }

    companion object {
        /** IDE tooltips are HTML, and a finding is untrusted, so every character of it is escaped. */
        fun tooltip(finding: Finding, placed: PlacedFinding): String {
            val text = "Codzee (${finding.severity.label}): ${placed.message}"
            return "<html>" + StringUtil.escapeXmlEntities(text).replace("\n", "<br>") + "</html>"
        }
    }
}

private class FindingGutterIcon(
    private val severity: Severity,
    private val tooltip: String,
    private val placed: PlacedFinding,
) : GutterIconRenderer(), DumbAware {
    override fun getIcon() = severity.icon
    override fun getTooltipText() = tooltip
    override fun getAccessibleName() = "Codzee finding, ${severity.label}"
    override fun isNavigateAction() = true
    override fun getClickAction(): AnAction = DumbAwareAction.create { e ->
        e.project?.let { ToolWindowManager.getInstance(it).getToolWindow(TOOL_WINDOW_ID)?.activate(null) }
    }
    override fun equals(other: Any?) = other is FindingGutterIcon && other.placed == placed && other.severity == severity
    override fun hashCode() = placed.hashCode()
}
