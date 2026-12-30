package io.codzee.review.ui

import com.intellij.testFramework.fixtures.BasePlatformTestCase
import com.intellij.ui.components.ActionLink
import com.intellij.util.ui.UIUtil
import io.codzee.review.api.Finding
import io.codzee.review.api.Scope
import io.codzee.review.api.Severity
import io.codzee.review.auth.AuthState
import io.codzee.review.review.OUT_OF_DATE
import io.codzee.review.review.Placed
import io.codzee.review.review.Review
import io.codzee.review.review.ReviewState
import io.codzee.review.review.contentHash
import io.codzee.review.review.placeFindings
import java.nio.file.Path
import javax.swing.JButton
import javax.swing.JComboBox
import javax.swing.JLabel
import javax.swing.plaf.basic.BasicHTML
import javax.swing.text.JTextComponent

class ReviewViewTest : BasePlatformTestCase() {
    private val calls = mutableListOf<String>()
    private val root = Path.of("/work/my-app")
    private val ready = ReviewState(looked = true, repos = listOf(root), repo = root, scopes = Scope.entries.associateWith { null })
    private val panel = CodzeePanel(
        object : AccountActions {
            override fun signIn() = Unit
            override fun cancelSignIn() = Unit
            override fun openBrowser(url: String) = Unit
        },
        object : ReviewActions {
            override fun review() { calls += "review" }
            override fun stopWaiting() { calls += "stop" }
            override fun chooseRepo(root: Path) { calls += "repo ${root.fileName}" }
            override fun chooseScope(scope: Scope) { calls += "scope $scope" }
            override fun openWebsite() { calls += "website" }
            override fun open(index: Int) { calls += "open $index" }
            override fun applyFix(index: Int) { calls += "fix $index" }
        },
    )

    private fun all() = UIUtil.uiTraverser(panel.component)
    private fun texts() = all().mapNotNull { (it as? JLabel)?.text ?: (it as? JTextComponent)?.text ?: (it as? ActionLink)?.text }.toList()
    private fun button(text: String) = all().filter(JButton::class.java).toList().firstOrNull { it.text == text }
    private fun links() = all().filter(ActionLink::class.java).toList()
    private fun box(name: String) = all().filter(JComboBox::class.java).first { it.name == name }!!
    private fun show(state: ReviewState, placed: Placed? = null) = panel.show(AuthState.SignedIn(null), state, placed)
    private fun finding(file: String, line: Int, severity: Severity, body: String) = Finding(file, line, null, severity, "bug", body, null)
    private fun review(vararg findings: Finding, leftOut: List<String> = emptyList()) =
        Review("r", root, findings.toList(), mapOf("src/a.py" to contentHash("one\ntwo\n"), "src/b.py" to contentHash("x\n")), emptyMap(), leftOut)

    fun `test each state before a review says what is going on`() {
        show(ReviewState(looked = true, trusted = false))
        assertTrue(texts().any { it.contains("haven't trusted") })
        show(ReviewState(looked = true))
        assertTrue(texts().any { it.contains("git repository") })
        show(ready)
        assertTrue("my-app" in texts())
        button("Review my changes")!!.doClick()
        assertEquals(listOf("review"), calls)
    }

    fun `test an empty scope can't be reviewed or chosen, and says why`() {
        val reasons = mapOf(Scope.ALL to "No changes to review", Scope.COMMITTED to "No commits on this branch yet", Scope.UNCOMMITTED to null)
        show(ready.copy(scopes = reasons))
        assertFalse(button("Review my changes")!!.isEnabled)
        assertTrue("No changes to review" in texts())
        box("scope").selectedItem = Scope.COMMITTED
        assertEquals(Scope.ALL, box("scope").selectedItem)
        assertEmpty(calls)
        box("scope").selectedItem = Scope.UNCOMMITTED
        assertEquals(listOf("scope UNCOMMITTED"), calls)
    }

    fun `test two repositories can be chosen between`() {
        val other = Path.of("/work/other")
        show(ready.copy(repos = listOf(root, other)))
        box("repository").selectedItem = other
        assertEquals(listOf("repo other"), calls)
    }

    fun `test while reviewing the button is off and waiting can be stopped`() {
        show(ready.copy(progress = "Sending your changes to Codzee..."))
        assertFalse(button("Review my changes")!!.isEnabled)
        assertNull(button("Stop waiting"))
        show(ready.copy(progress = "Codzee is reviewing your changes.", canStop = true))
        button("Stop waiting")!!.doClick()
        assertEquals(listOf("stop"), calls)
    }

    fun `test an unconnected repository offers the website`() {
        show(ready.copy(error = "Reviews are paused"))
        assertNull(button("Open Codzee website"))
        show(ready.copy(error = "Connect this repository to Codzee first", connect = true))
        button("Open Codzee website")!!.doClick()
        assertEquals(listOf("website"), calls)
    }

    fun `test findings are listed by file and severity, and one opens with its full text`() {
        val r = review(finding("src/b.py", 1, Severity.MINOR, "Later"), finding("src/a.py", 2, Severity.MINOR, "Unused"), finding("src/a.py", 2, Severity.CRITICAL, "**Wrong total.** It ignores `x`."), leftOut = listOf(".env"))
        val placed = Placed(r, placeFindings(r.findings, r.sentHashes, mapOf("src/a.py" to "one\ntwo\n", "src/b.py" to "changed\n")))
        show(ready.copy(review = r), placed)
        assertEquals(listOf("Wrong total.", "Unused", "Later"), links().map { it.text })
        val t = texts()
        assertTrue("3 findings: 1 critical, 2 minor" in t)
        assertTrue("Critical  2" in t)
        assertTrue("Left out because they look like secrets: .env" in t)
        assertEquals(1, t.count { it == OUT_OF_DATE })
        assertFalse(t.any { it.startsWith("Fixing these is optional") })
        links().first().doClick()
        assertEquals(listOf("open 2"), calls)
        assertTrue("Critical · bug\n\nWrong total. It ignores x." in texts())
    }

    fun `test Apply fix is there only for a suggested change, then says fixed, or why not`() {
        val r = review(finding("src/a.py", 1, Severity.MAJOR, "x").copy(suggestion = "y"), finding("src/a.py", 2, Severity.MINOR, "z"))
        val places = placeFindings(r.findings, r.sentHashes, mapOf("src/a.py" to "one\ntwo\n"))
        show(ready.copy(review = r), Placed(r, places))
        assertEquals(1, all().filter(JButton::class.java).toList().count { it.text == "Apply fix" })
        button("Apply fix")!!.doClick()
        assertEquals(listOf("fix 0"), calls)
        show(ready.copy(review = r), Placed(r, places, problem = 0 to "This fix no longer matches the file"))
        assertTrue("This fix no longer matches the file" in texts())
        show(ready.copy(review = r), Placed(r, places, fixed = setOf(0)))
        assertNull(button("Apply fix"))
        assertTrue("Fixed" in texts())
    }

    private fun rowText(name: String, value: Any): String {
        @Suppress("UNCHECKED_CAST")
        val renderer = box(name).renderer as javax.swing.ListCellRenderer<Any>
        val row = renderer.getListCellRendererComponent(javax.swing.JList(), value, 0, false, false)
        return (row as com.intellij.ui.SimpleColoredComponent).getCharSequence(false).toString()
    }

    fun `test the drop-downs show folder names as they are, and why a choice is empty`() {
        val odd = Path.of("/w/<html><b>x")
        show(ready.copy(repos = listOf(root, odd), scopes = Scope.entries.associateWith { if (it == Scope.UNCOMMITTED) "nothing here" else null }))
        assertEquals("<html><b>x", rowText("repository", odd))
        assertEquals("Uncommitted changes (nothing here)", rowText("scope", Scope.UNCOMMITTED))
        assertEquals("All changes", rowText("scope", Scope.ALL))
    }

    fun `test the plugin knows its own version`() {
        assertTrue(io.codzee.review.auth.pluginVersion(), Regex("""\d+\.\d+\.\d+.*""").matches(io.codzee.review.auth.pluginVersion()))
    }

    fun `test every control has a name for screen readers`() {
        val r = review(finding("src/a.py", 1, Severity.MAJOR, "x").copy(suggestion = "y"), leftOut = listOf(".env"))
        val places = Placed(r, placeFindings(r.findings, r.sentHashes, mapOf("src/a.py" to "one\ntwo\n")))
        for (state in listOf(ready.copy(review = r), ready.copy(progress = "p", canStop = true), ready.copy(error = "e", connect = true, repos = listOf(root, Path.of("/x"))))) {
            show(state, places)
            for (c in all()) if (c is javax.swing.AbstractButton || c is JComboBox<*>) {
                if (c.parent is JComboBox<*>) continue
                val name = c.accessibleContext.accessibleName ?: all().filter(JLabel::class.java).toList().firstOrNull { it.labelFor === c }?.text
                assertFalse("no name: $c", name.isNullOrBlank())
                assertTrue("not reachable by keyboard: $c", c.isFocusable)
            }
        }
    }

    fun `test only minor findings are called optional, and none says so`() {
        show(ready.copy(review = review(finding("src/a.py", 1, Severity.MINOR, "x"))))
        assertTrue(texts().any { it.startsWith("Fixing these is optional, except security") })
        assertTrue("1 finding: 1 minor" in texts())
        show(ready.copy(review = review()))
        assertTrue("No issues found." in texts())
    }

    fun `test a finding is never shown as HTML`() {
        show(ready.copy(review = review(finding("<html><b>x", 1, Severity.MAJOR, "<html><img src=x>"))))
        assertEquals("<html><img src=x>", links().single().text)
        assertEquals("<html>&lt;html&gt;&lt;img src=x&gt;</html>", links().single().toolTipText)
        for (c in all()) if (c is javax.swing.JComponent) assertNull(c.getClientProperty(BasicHTML.propertyKey))
    }
}
