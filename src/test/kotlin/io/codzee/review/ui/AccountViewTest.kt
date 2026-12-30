package io.codzee.review.ui

import com.intellij.openapi.actionSystem.ActionManager
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import com.intellij.util.ui.UIUtil
import io.codzee.review.api.Account
import io.codzee.review.auth.AuthState
import javax.swing.JButton
import javax.swing.JLabel
import javax.swing.plaf.basic.BasicHTML
import javax.swing.text.JTextComponent

class AccountViewTest : BasePlatformTestCase() {
    private val calls = mutableListOf<String>()
    private val panel = CodzeePanel(object : AccountActions {
        override fun signIn() { calls += "signIn" }
        override fun cancelSignIn() { calls += "cancel" }
        override fun openBrowser(url: String) { calls += url }
    }, object : ReviewActions {
        override fun review() = Unit
        override fun stopWaiting() = Unit
        override fun chooseRepo(root: java.nio.file.Path) = Unit
        override fun chooseScope(scope: io.codzee.review.api.Scope) = Unit
        override fun openWebsite() = Unit
        override fun open(index: Int) = Unit
        override fun applyFix(index: Int) = Unit
    })
    private fun show(state: AuthState) = panel.show(state, io.codzee.review.review.ReviewState(), null)

    private fun texts() = UIUtil.uiTraverser(panel.component).mapNotNull { (it as? JLabel)?.text ?: (it as? JTextComponent)?.text }.toList()
    private fun buttons() = UIUtil.uiTraverser(panel.component).filter(JButton::class.java).toList()
    private fun click(name: String) = buttons().single { it.text == name }.doClick()

    fun `test signed out shows why and a Sign in button`() {
        show(AuthState.SignedOut("The sign-in code expired. Click Sign in for a new one."))
        assertTrue("The sign-in code expired. Click Sign in for a new one." in texts())
        click("Sign in")
        assertEquals(listOf("signIn"), calls)
    }

    fun `test waiting shows the code, the warning and three buttons`() {
        show(AuthState.WaitingForBrowser("WDJB-MJHT", "https://www.codzee.io/activate?code=WDJB-MJHT"))
        assertTrue("WDJB-MJHT" in texts())
        assertTrue("Check that the browser shows the same code. Only connect if you started this sign-in yourself." in texts())
        assertEquals(listOf("Copy code", "Open browser", "Cancel"), buttons().map { it.text })
        click("Open browser")
        click("Cancel")
        assertEquals(listOf("https://www.codzee.io/activate?code=WDJB-MJHT", "cancel"), calls)
    }

    fun `test signed in shows the account and reviews left, never as HTML`() {
        show(AuthState.SignedIn(Account("<html><b>Acme", "<html>dev", 20, 6, 14, "2027-01-01T00:00:00.000Z")))
        assertTrue("14 of 20 editor reviews left this month, resets 1 January" in texts())
        show(AuthState.SignedIn(Account("Acme", "<html><b>dev", 20, 6, 14, "2027-01-01T00:00:00.000Z")))
        val label = UIUtil.uiTraverser(panel.component).filter(JLabel::class.java).first { it.text.contains("dev") }!!
        assertEquals("<html><b>dev · Acme", label.text)
        assertNull(label.getClientProperty(BasicHTML.propertyKey))
    }

    fun `test the menu has its actions`() {
        for (id in listOf("Codzee.Open", "Codzee.Review", "Codzee.SignIn", "Codzee.SignOut")) assertNotNull(id, ActionManager.getInstance().getAction(id))
    }
}
