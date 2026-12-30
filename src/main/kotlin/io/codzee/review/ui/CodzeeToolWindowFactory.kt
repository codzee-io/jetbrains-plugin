package io.codzee.review.ui

import com.intellij.icons.AllIcons
import com.intellij.ide.BrowserUtil
import com.intellij.openapi.actionSystem.ActionManager
import com.intellij.openapi.actionSystem.DefaultActionGroup
import com.intellij.openapi.application.EDT
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.project.DumbAware
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.openapi.project.Project
import com.intellij.openapi.wm.ToolWindow
import com.intellij.openapi.wm.ToolWindowFactory
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.content.ContentFactory
import com.intellij.util.ui.JBUI
import io.codzee.review.auth.AuthState
import io.codzee.review.auth.CodzeeAccountService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import javax.swing.JComponent

const val TOOL_WINDOW_ID = "Codzee"

/** Work that belongs to one project's Codzee window; it stops when the project closes. */
@Service(Service.Level.PROJECT)
class CodzeeWindowScope(val scope: CoroutineScope)

class CodzeeToolWindowFactory : ToolWindowFactory, DumbAware {
    override fun createToolWindowContent(project: Project, toolWindow: ToolWindow) {
        val account = CodzeeAccountService.getInstance().controller
        val panel = CodzeePanel(object : AccountActions {
            override fun signIn() = account.signIn()
            override fun cancelSignIn() = account.cancelSignIn()
            override fun openBrowser(url: String) = BrowserUtil.browse(url)
        })
        val content = ContentFactory.getInstance().createContent(panel.component, null, false)
        toolWindow.contentManager.addContent(content)
        toolWindow.setTitleActions(listOf(DumbAwareAction.create("Refresh", AllIcons.Actions.Refresh) { account.refresh() }))
        toolWindow.setAdditionalGearActions(DefaultActionGroup(listOfNotNull(ActionManager.getInstance().getAction("Codzee.SignOut"))))

        val job = project.service<CodzeeWindowScope>().scope.launch(Dispatchers.EDT) { account.state.collect(panel::show) }
        content.setDisposer { job.cancel() }
    }
}

class CodzeePanel(private val actions: AccountActions) {
    private val column = Column()
    val component: JComponent = JBScrollPane(column).apply { border = JBUI.Borders.empty() }

    fun show(state: AuthState) {
        column.removeAll()
        accountView(state, actions).forEach(column::add)
        column.revalidate()
        column.repaint()
    }
}
