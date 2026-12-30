package io.codzee.review.ui

import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.openapi.wm.ToolWindowManager
import io.codzee.review.auth.AuthState
import io.codzee.review.auth.CodzeeAccountService
import io.codzee.review.review.CodzeeReviewService

private fun openWindow(e: AnActionEvent) {
    e.project?.let { ToolWindowManager.getInstance(it).getToolWindow(TOOL_WINDOW_ID)?.activate(null) }
}

class OpenCodzeeAction : DumbAwareAction() {
    override fun getActionUpdateThread() = ActionUpdateThread.BGT
    override fun update(e: AnActionEvent) { e.presentation.isEnabled = e.project != null }
    override fun actionPerformed(e: AnActionEvent) = openWindow(e)
}

class SignInAction : DumbAwareAction() {
    override fun getActionUpdateThread() = ActionUpdateThread.BGT
    override fun update(e: AnActionEvent) {
        e.presentation.isEnabled = e.project != null && CodzeeAccountService.getInstance().controller.state.value is AuthState.SignedOut
    }
    override fun actionPerformed(e: AnActionEvent) {
        openWindow(e)
        CodzeeAccountService.getInstance().controller.signIn()
    }
}

class ReviewAction : DumbAwareAction() {
    override fun getActionUpdateThread() = ActionUpdateThread.BGT
    override fun update(e: AnActionEvent) {
        val project = e.project
        e.presentation.isEnabled = project != null && CodzeeAccountService.getInstance().controller.state.value is AuthState.SignedIn &&
            CodzeeReviewService.getInstance(project).controller.state.value.progress == null
    }
    override fun actionPerformed(e: AnActionEvent) {
        val project = e.project ?: return
        openWindow(e)
        CodzeeReviewService.getInstance(project).controller.review()
    }
}

class SignOutAction : DumbAwareAction() {
    override fun getActionUpdateThread() = ActionUpdateThread.BGT
    override fun update(e: AnActionEvent) {
        e.presentation.isEnabled = CodzeeAccountService.getInstance().controller.state.value is AuthState.SignedIn
    }
    override fun actionPerformed(e: AnActionEvent) = CodzeeAccountService.getInstance().controller.signOut()
}
