package io.codzee.review.ui

import com.intellij.openapi.ide.CopyPasteManager
import com.intellij.util.ui.JBFont
import com.intellij.util.ui.NamedColorUtil
import io.codzee.review.api.allowanceLine
import io.codzee.review.auth.AuthState
import java.awt.datatransfer.StringSelection
import javax.swing.JComponent

interface AccountActions {
    fun signIn()
    fun cancelSignIn()
    fun openBrowser(url: String)
}

/** The parts of the window that show the account, for each state. */
fun accountView(state: AuthState, actions: AccountActions): List<JComponent> = when (state) {
    AuthState.Loading -> listOf(plainLabel("Loading..."))
    AuthState.Starting -> listOf(plainLabel("Starting sign-in..."), row(button("Cancel", actions::cancelSignIn)))
    is AuthState.SignedOut -> listOfNotNull(
        plainText("Review your changes with Codzee before you push."),
        state.message?.let(::plainText),
        row(button("Sign in", actions::signIn)),
    )
    is AuthState.WaitingForBrowser -> listOf(
        plainLabel("Your sign-in code"),
        plainText(state.userCode).apply {
            font = JBFont.create(font).biggerOn(14f).asBold()
            accessibleContext.accessibleName = "Sign-in code"
        },
        plainText("Check that the browser shows the same code. Only connect if you started this sign-in yourself."),
        row(
            button("Copy code") { CopyPasteManager.getInstance().setContents(StringSelection(state.userCode)) },
            button("Open browser") { actions.openBrowser(state.url) },
            button("Cancel", actions::cancelSignIn),
        ),
    )
    is AuthState.SignedIn -> listOfNotNull(
        state.account?.let { plainLabel("${it.login} · ${it.workspace}") },
        state.account?.let { plainText(allowanceLine(it)) },
        state.error?.let { plainText(it).apply { foreground = NamedColorUtil.getErrorForeground() } },
    )
}
