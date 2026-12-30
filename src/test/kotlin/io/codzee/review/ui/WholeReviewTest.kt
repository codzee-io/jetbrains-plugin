package io.codzee.review.ui

import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.command.WriteCommandAction
import com.intellij.openapi.editor.Document
import com.intellij.openapi.editor.impl.DocumentMarkupModel
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.testFramework.HeavyPlatformTestCase
import com.intellij.testFramework.PlatformTestUtil
import com.intellij.testFramework.PsiTestUtil
import com.intellij.testFramework.replaceService
import io.codzee.review.FakeCodzee
import io.codzee.review.auth.AuthState
import io.codzee.review.auth.CodzeeAccountService
import io.codzee.review.auth.PasswordSafeStore
import io.codzee.review.git.TestRepos
import io.codzee.review.review.CodzeeReviewService
import io.codzee.review.review.ReviewMemoryService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel

/** The real services in a real project with a real git repository, against the pretend Codzee. */
class WholeReviewTest : HeavyPlatformTestCase() {
    private val repos = TestRepos()
    private val codzee = FakeCodzee()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    override fun setUp() {
        super.setUp()
        System.setProperty("codzee.api.url", codzee.url)
        PasswordSafeStore(codzee.url).set(codzee.token)
        ApplicationManager.getApplication().replaceService(CodzeeAccountService::class.java, CodzeeAccountService(scope), testRootDisposable)
        ReviewMemoryService().consented = true
    }

    override fun tearDown() {
        try {
            FileEditorManager.getInstance(project).run { openFiles.forEach(::closeFile) }
            PasswordSafeStore(codzee.url).set(null)
            System.clearProperty("codzee.api.url")
            ReviewMemoryService().consented = false
            scope.cancel()
            codzee.stop()
        } catch (e: Throwable) {
            addSuppressedException(e)
        } finally {
            super.tearDown()
            repos.delete()
        }
    }

    private fun until(what: String, condition: () -> Boolean) = PlatformTestUtil.waitWithEventsDispatching(what, condition, 20)
    private fun marks(d: Document) = DocumentMarkupModel.forDocument(d, project, true).allHighlighters.count { it.gutterIconRenderer?.accessibleName?.startsWith("Codzee") == true }
    private fun edit(d: Document, change: () -> Unit) = WriteCommandAction.runWriteCommandAction(project) { change() }

    fun `test unsaved text is reviewed, findings follow the file, and signing out removes them`() {
        val repo = repos.make()
        val root = LocalFileSystem.getInstance().refreshAndFindFileByNioFile(repo.work)!!
        PsiTestUtil.addContentRoot(module, root)
        val file = root.findChild("a.txt")!!
        FileEditorManager.getInstance(project).openFile(file, true)
        val document = FileDocumentManager.getInstance().getDocument(file)!!
        edit(document) { document.setText("first\nsecond\nthird\n") }

        val account = CodzeeAccountService.getInstance().controller
        until("not signed in") { account.state.value is AuthState.SignedIn }
        val service = CodzeeReviewService.getInstance(project)
        service.controller.review()
        until("no findings: ${service.controller.state.value.error}") { service.placed.value != null }

        assertEquals("first\nsecond\nthird\n", service.controller.state.value.review!!.sent["a.txt"])
        assertEquals(7, codzee.used)
        until("not highlighted") { marks(document) == 3 }

        edit(document) { document.insertString(0, "new line\n") }
        until("still highlighted") { marks(document) == 0 }
        assertTrue(service.placed.value!!.findings.all { it.outOfDate })

        edit(document) { document.deleteString(0, "new line\n".length) }
        until("highlights did not come back") { marks(document) == 3 }

        account.signOut()
        until("findings still there") { service.placed.value == null && marks(document) == 0 }
        assertFalse(ReviewMemoryService().consented)
    }
}
