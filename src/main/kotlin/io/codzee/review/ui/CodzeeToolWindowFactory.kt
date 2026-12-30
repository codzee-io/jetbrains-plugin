package io.codzee.review.ui

import com.intellij.icons.AllIcons
import com.intellij.ide.BrowserUtil
import com.intellij.openapi.actionSystem.ActionManager
import com.intellij.openapi.actionSystem.DefaultActionGroup
import com.intellij.openapi.application.ApplicationActivationListener
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.EDT
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.fileEditor.FileEditorManagerEvent
import com.intellij.openapi.fileEditor.FileEditorManagerListener
import com.intellij.openapi.fileEditor.OpenFileDescriptor
import com.intellij.openapi.project.DumbAware
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.VirtualFileManager
import com.intellij.openapi.vfs.newvfs.BulkFileListener
import com.intellij.openapi.vfs.newvfs.events.VFileEvent
import com.intellij.openapi.wm.IdeFrame
import com.intellij.openapi.wm.ToolWindow
import com.intellij.openapi.wm.ToolWindowFactory
import com.intellij.openapi.wm.ex.ToolWindowManagerListener
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.content.ContentFactory
import com.intellij.util.ui.JBUI
import io.codzee.review.api.Scope
import io.codzee.review.api.WEB_URL
import io.codzee.review.auth.AuthState
import io.codzee.review.auth.CodzeeAccountService
import io.codzee.review.review.CodzeeReviewService
import io.codzee.review.review.Placed
import io.codzee.review.review.Review
import io.codzee.review.review.ReviewState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.awt.Component
import java.awt.Container
import java.awt.KeyboardFocusManager
import java.nio.file.Path
import javax.swing.JComponent
import javax.swing.SwingUtilities

const val TOOL_WINDOW_ID = "Codzee"

/** Work that belongs to one project's Codzee window; it stops when the project closes. */
@Service(Service.Level.PROJECT)
class CodzeeWindowScope(val scope: CoroutineScope)

class CodzeeToolWindowFactory : ToolWindowFactory, DumbAware {
    override fun createToolWindowContent(project: Project, toolWindow: ToolWindow) {
        val account = CodzeeAccountService.getInstance().controller
        val service = CodzeeReviewService.getInstance(project)
        val scope = project.service<CodzeeWindowScope>().scope

        val panel = CodzeePanel(
            object : AccountActions {
                override fun signIn() = account.signIn()
                override fun cancelSignIn() = account.cancelSignIn()
                override fun openBrowser(url: String) = BrowserUtil.browse(url)
            },
            object : ReviewActions {
                override fun review() = service.controller.review()
                override fun stopWaiting() = service.controller.stopWaiting()
                override fun chooseRepo(root: Path) = service.controller.chooseRepo(root)
                override fun chooseScope(scope: Scope) = service.controller.chooseScope(scope)
                override fun openWebsite() = BrowserUtil.browse(WEB_URL)
                override fun applyFix(index: Int) = service.applyFix(index)
                override fun open(index: Int) {
                    val review = service.controller.state.value.review ?: return
                    scope.launch { openFinding(project, service, review, index) }
                }
            },
        )
        val content = ContentFactory.getInstance().createContent(panel.component, null, false)
        toolWindow.contentManager.addContent(content)
        toolWindow.setTitleActions(listOf(DumbAwareAction.create("Refresh", AllIcons.Actions.Refresh) {
            account.refresh()
            service.controller.refresh()
        }))
        toolWindow.setAdditionalGearActions(DefaultActionGroup(listOfNotNull(ActionManager.getInstance().getAction("Codzee.SignOut"))))

        val job = scope.launch(Dispatchers.EDT) {
            combine(account.state, service.controller.state, service.placed) { a, r, p -> Triple(a, r, p) }
                .collect { (a, r, p) -> panel.show(a, r, p) }
        }
        content.setDisposer { job.cancel() }
        watchFiles(project, toolWindow, service, scope)
    }

    private suspend fun openFinding(project: Project, service: CodzeeReviewService, review: Review, index: Int) {
        val finding = review.findings.getOrNull(index) ?: return
        val file = withContext(Dispatchers.IO) { service.fileOf(review, finding.file) } ?: return
        withContext(Dispatchers.EDT) {
            if (file.isValid) OpenFileDescriptor(project, file, (finding.startLine ?: finding.line) - 1, 0).navigate(true)
        }
    }

    /** Keeps the window in step with the files, the open editor and git. Only looks at git while the window is showing. */
    @OptIn(FlowPreview::class)
    private fun watchFiles(project: Project, toolWindow: ToolWindow, service: CodzeeReviewService, scope: CoroutineScope) {
        val looks = MutableSharedFlow<Unit>(extraBufferCapacity = 1, onBufferOverflow = BufferOverflow.DROP_OLDEST)
        scope.launch(Dispatchers.EDT) {
            looks.debounce(500).collect {
                val signedIn = CodzeeAccountService.getInstance().controller.state.value is AuthState.SignedIn
                if (toolWindow.isVisible && signedIn && service.controller.state.value.progress == null) service.controller.refresh()
            }
        }
        val bus = project.messageBus.connect(toolWindow.disposable)
        bus.subscribe(FileEditorManagerListener.FILE_EDITOR_MANAGER, object : FileEditorManagerListener {
            override fun selectionChanged(event: FileEditorManagerEvent) { looks.tryEmit(Unit) }
        })
        bus.subscribe(VirtualFileManager.VFS_CHANGES, object : BulkFileListener {
            override fun after(events: List<VFileEvent>) { looks.tryEmit(Unit) }
        })
        bus.subscribe(ToolWindowManagerListener.TOPIC, object : ToolWindowManagerListener {
            override fun toolWindowShown(shown: ToolWindow) { if (shown.id == TOOL_WINDOW_ID) looks.tryEmit(Unit) }
        })
        ApplicationManager.getApplication().messageBus.connect(toolWindow.disposable)
            .subscribe(ApplicationActivationListener.TOPIC, object : ApplicationActivationListener {
                override fun applicationActivated(ideFrame: IdeFrame) { looks.tryEmit(Unit) }
            })
    }
}

class CodzeePanel(private val accountActions: AccountActions, private val reviewActions: ReviewActions) {
    private val column = Column()
    val component: JComponent = JBScrollPane(column).apply { border = JBUI.Borders.empty() }

    private var last = Triple<AuthState, ReviewState, Placed?>(AuthState.Loading, ReviewState(), null)
    private var selected: Int? = null

    fun show(account: AuthState, review: ReviewState, placed: Placed?) {
        if (review.review !== last.second.review) selected = null
        last = Triple(account, review, placed)
        val focused = KeyboardFocusManager.getCurrentKeyboardFocusManager().focusOwner
            ?.takeIf { SwingUtilities.isDescendingFrom(it, column) }?.name
        column.removeAll()
        accountView(account, accountActions).forEach(column::add)
        if (account is AuthState.SignedIn) reviewView(review, placed, selected, selecting).forEach(column::add)
        column.revalidate()
        column.repaint()
        // The controls are new ones, so the keyboard goes back to the one it was on.
        if (focused != null) find(column, focused)?.requestFocusInWindow()
    }

    private val selecting = object : ReviewActions by reviewActions {
        override fun open(index: Int) {
            selected = index
            show(last.first, last.second, last.third)
            reviewActions.open(index)
        }
    }

    private fun find(parent: Container, name: String): Component? = parent.components.firstNotNullOfOrNull {
        if (it.name == name) it else (it as? Container)?.let { child -> find(child, name) }
    }
}
