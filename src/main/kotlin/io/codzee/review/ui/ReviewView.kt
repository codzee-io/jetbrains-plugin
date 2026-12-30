package io.codzee.review.ui

import com.intellij.icons.AllIcons
import com.intellij.openapi.ui.ComboBox
import com.intellij.openapi.util.text.StringUtil
import com.intellij.ui.ColoredListCellRenderer
import com.intellij.ui.SimpleTextAttributes
import com.intellij.ui.components.ActionLink
import com.intellij.util.ui.JBFont
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.NamedColorUtil
import com.intellij.util.ui.UIUtil
import io.codzee.review.api.Finding
import io.codzee.review.api.Scope
import io.codzee.review.api.Severity
import io.codzee.review.review.OUT_OF_DATE
import io.codzee.review.review.Placed
import io.codzee.review.review.ReviewState
import io.codzee.review.review.findingTitle
import io.codzee.review.review.groupFindings
import io.codzee.review.review.plainMarkdown
import java.awt.BorderLayout
import java.nio.file.Path
import javax.swing.JComponent
import javax.swing.JList
import javax.swing.JPanel

interface ReviewActions {
    fun review()
    fun stopWaiting()
    fun chooseRepo(root: Path)
    fun chooseScope(scope: Scope)
    fun openWebsite()
    fun open(index: Int)
    fun applyFix(index: Int)
}

private const val ONLY_MINOR = "Fixing these is optional, except security or data loss problems. You don't need another review after every small fix."

private val Scope.label: String get() = when (this) {
    Scope.ALL -> "All changes"
    Scope.COMMITTED -> "Committed changes"
    Scope.UNCOMMITTED -> "Uncommitted changes"
}

/** "3 findings: 1 critical, 2 minor". */
fun countLine(findings: List<Finding>): String {
    if (findings.isEmpty()) return "No issues found."
    val counts = Severity.entries.mapNotNull { s -> findings.count { it.severity == s }.takeIf { it > 0 }?.let { "$it ${s.name.lowercase()}" } }
    return "${findings.size} finding${if (findings.size == 1) "" else "s"}: ${counts.joinToString(", ")}"
}

/** The review part of the window. [placed] has the findings' places, once known; [selected] is the finding shown in full. */
fun reviewView(state: ReviewState, placed: Placed?, selected: Int?, actions: ReviewActions): List<JComponent> = buildList {
    if (!state.trusted) {
        add(plainText("Codzee doesn't run git in a project you haven't trusted. Trust this project in the IDE, then click Refresh."))
        return@buildList
    }
    if (!state.looked) {
        add(plainLabel("Looking for your changes..."))
        return@buildList
    }
    if (state.repo == null) {
        add(plainText(state.error ?: "Open a project that is a git repository to review its changes."))
        return@buildList
    }
    val busy = state.progress != null
    add(repositoryRow(state, busy, actions))
    add(scopeRow(state, busy, actions))
    val reason = state.scopes?.get(state.scope)
    if (reason != null && !busy) add(plainText(reason).muted())
    add(row(button("Review my changes", actions::review).apply { isEnabled = !busy && reason == null; name = "review" }))

    state.progress?.let {
        add(plainText(it).named("Progress"))
        if (state.canStop) add(row(button("Stop waiting", actions::stopWaiting)))
    }
    state.error?.let {
        add(plainText(it).apply { foreground = NamedColorUtil.getErrorForeground() }.named("Error"))
        if (state.connect) add(row(button("Open Codzee website", actions::openWebsite)))
    }
    state.note?.let { add(plainText(it)) }
    if (state.review != null) addAll(findingsView(state, placed?.takeIf { it.review === state.review }, selected, actions))
}

/** Rows of a drop-down. The text is shown as it is, never as HTML. */
private fun <T : Any> rowRenderer(draw: ColoredListCellRenderer<T>.(T) -> Unit) = object : ColoredListCellRenderer<T>() {
    override fun customizeCellRenderer(list: JList<out T>, value: T?, index: Int, selected: Boolean, hasFocus: Boolean) {
        if (value != null) draw(value)
    }
}

private fun repositoryRow(state: ReviewState, busy: Boolean, actions: ReviewActions): JComponent {
    if (state.repos.size < 2) return row(plainLabel("Repository"), plainLabel(state.repo!!.fileName.toString()))
    val box = ComboBox(state.repos.toTypedArray()).apply {
        renderer = rowRenderer { root -> append(root.fileName.toString()) }
        selectedItem = state.repo
        isEnabled = !busy
        name = "repository"
        addActionListener { (selectedItem as? Path)?.takeIf { it != state.repo }?.let(actions::chooseRepo) }
    }
    return row(plainLabel("Repository").apply { labelFor = box }, box)
}

private fun scopeRow(state: ReviewState, busy: Boolean, actions: ReviewActions): JComponent {
    val box = ComboBox(Scope.entries.toTypedArray()).apply {
        renderer = rowRenderer { scope ->
            val reason = state.scopes?.get(scope)
            if (reason == null) append(scope.label)
            else append("${scope.label} ($reason)", SimpleTextAttributes.GRAYED_ATTRIBUTES)
        }
        selectedItem = state.scope
        isEnabled = !busy
        name = "scope"
        addActionListener {
            val choice = selectedItem as? Scope ?: return@addActionListener
            when {
                choice == state.scope -> Unit
                // Nothing to review there: the reason is beside it in the list.
                state.scopes?.get(choice) != null -> selectedItem = state.scope
                else -> actions.chooseScope(choice)
            }
        }
    }
    return row(plainLabel("Review").apply { labelFor = box }, box)
}

private fun findingsView(state: ReviewState, placed: Placed?, selected: Int?, actions: ReviewActions): List<JComponent> = buildList {
    val review = state.review!!
    val findings = review.findings
    add(plainLabel(countLine(findings)).apply { font = JBFont.label().asBold() })
    if (findings.isNotEmpty() && findings.all { it.severity == Severity.MINOR }) add(plainText(ONLY_MINOR).muted())
    for ((file, items) in groupFindings(findings)) {
        add(plainLabel(file).apply { icon = AllIcons.FileTypes.Any_type })
        for (index in items) add(findingRow(findings[index], index, placed, index == selected, actions))
    }
    findings.getOrNull(selected ?: -1)?.let { f ->
        add(JPanel(BorderLayout()).apply {
            isOpaque = false
            border = JBUI.Borders.compound(JBUI.Borders.customLineTop(JBUI.CurrentTheme.ToolWindow.borderColor()), JBUI.Borders.emptyTop(10))
            add(plainText("${f.severity.label} · ${f.category}\n\n${plainMarkdown(f.body)}").named("Finding details"))
        })
    }
    if (review.leftOut.isNotEmpty()) add(plainText("Left out because they look like secrets: ${review.leftOut.joinToString(", ")}").muted())
}

private fun findingRow(f: Finding, index: Int, placed: Placed?, selected: Boolean, actions: ReviewActions): JComponent {
    val fixed = placed != null && index in placed.fixed
    val outOfDate = !fixed && placed?.findings?.get(index)?.outOfDate == true
    val title = findingTitle(f.body)
    val link = ActionLink("") { actions.open(index) }.apply {
        putClientProperty("html.disable", true)
        text = title
        name = "finding-$index"
        // A long title is cut short in a narrow window. Tooltips are HTML, so the title is escaped.
        toolTipText = "<html>${StringUtil.escapeXmlEntities(title)}</html>"
        if (selected) font = font.deriveFont(java.awt.Font.BOLD)
        accessibleContext.accessibleName = "${f.severity.label}, line ${f.line}, $title" + if (outOfDate) ", may be out of date" else ""
    }
    return JPanel(BorderLayout(JBUI.scale(8), JBUI.scale(2))).apply {
        isOpaque = false
        border = JBUI.Borders.emptyLeft(12)
        // The severity is always a word too, never only a colour.
        add(plainLabel("${f.severity.label}  ${f.line}").apply { icon = f.severity.icon }, BorderLayout.WEST)
        add(link, BorderLayout.CENTER)
        if (fixed) add(plainLabel("Fixed").apply { icon = AllIcons.General.InspectionsOK }, BorderLayout.EAST)
        else if (f.suggestion != null) add(button("Apply fix") { actions.applyFix(index) }.apply {
            name = "fix-$index"
            accessibleContext.accessibleName = "Apply fix: $title"
        }, BorderLayout.EAST)
        val problem = placed?.problem?.takeIf { it.first == index && !fixed }?.second
        if (problem != null) add(plainText(problem).apply { foreground = NamedColorUtil.getErrorForeground() }, BorderLayout.SOUTH)
        else if (outOfDate) add(plainText(OUT_OF_DATE).muted(), BorderLayout.SOUTH)
    }
}

private fun <T : JComponent> T.muted(): T = apply { foreground = UIUtil.getContextHelpForeground() }
private fun <T : JComponent> T.named(name: String): T = apply { accessibleContext.accessibleName = name }
