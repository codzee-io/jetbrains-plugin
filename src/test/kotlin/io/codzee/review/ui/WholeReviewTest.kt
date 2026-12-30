package io.codzee.review.ui

import com.intellij.codeInsight.intention.IntentionManager
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.WriteAction
import com.intellij.openapi.command.WriteCommandAction
import com.intellij.openapi.command.undo.UndoManager
import com.intellij.openapi.editor.Document
import com.intellij.openapi.editor.impl.DocumentMarkupModel
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.psi.PsiDocumentManager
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
import kotlinx.coroutines.delay
import java.nio.file.Files
import kotlin.io.path.writeText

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
        CodzeeReviewService.sleep = { delay(it / 50) }
    }

    override fun tearDown() {
        try {
            FileEditorManager.getInstance(project).run { openFiles.forEach(::closeFile) }
            PasswordSafeStore(codzee.url).set(null)
            CodzeeReviewService.sleep = { delay(it) }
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

    private lateinit var work: java.nio.file.Path

    /** Signs in and reviews a.txt with this text. The pretend Codzee suggests a fix for lines 1 and 2, and none for line 3. */
    private fun reviewed(text: String = "first\nsecond\nthird\n"): Pair<CodzeeReviewService, Document> {
        work = repos.make().work
        val root = LocalFileSystem.getInstance().refreshAndFindFileByNioFile(work)!!
        PsiTestUtil.addContentRoot(module, root)
        val file = root.findChild("a.txt")!!
        FileEditorManager.getInstance(project).openFile(file, true)
        val document = FileDocumentManager.getInstance().getDocument(file)!!
        edit(document) { document.setText(text) }
        until("not signed in") { CodzeeAccountService.getInstance().controller.state.value is AuthState.SignedIn }
        val service = CodzeeReviewService.getInstance(project)
        service.controller.review()
        until("no findings: ${service.controller.state.value.error}") { service.placed.value != null }
        return service to document
    }

    private fun editor() = FileEditorManager.getInstance(project).selectedTextEditor!!
    private fun undo() = UndoManager.getInstance(project).undo(FileEditorManager.getInstance(project).selectedEditor)

    fun `test fixes apply one by one, and one undo takes back one fix`() {
        val (service, document) = reviewed()
        service.applyFix(0)
        until("first fix missing") { document.text == "first  # fixed by Codzee\nsecond\nthird\n" }
        until("not marked fixed") { service.placed.value!!.fixed == setOf(0) }
        assertTrue(service.placed.value!!.findings.all { it.outOfDate })

        // The file changed, but the second finding's own line didn't.
        service.applyFix(1)
        until("second fix missing") { document.text == "first  # fixed by Codzee\nsecond  # fixed by Codzee\nthird\n" }
        undo()
        assertEquals("first  # fixed by Codzee\nsecond\nthird\n", document.text)
        until("still marked fixed") { service.placed.value!!.fixed == setOf(0) }
        undo()
        // As with any two edits, going back to one in another place first moves the caret there.
        if (document.text != "first\nsecond\nthird\n") undo()
        assertEquals("first\nsecond\nthird\n", document.text)
        until("not current again") { service.placed.value!!.fixed.isEmpty() && service.placed.value!!.findings.none { it.outOfDate } }
    }

    fun `test a fix is refused when its lines changed, or the file is read-only`() {
        val (service, document) = reviewed()
        edit(document) { document.replaceString(0, 5, "FIRST") }
        service.applyFix(0)
        until("no reason") { service.placed.value!!.problem == 0 to "This fix no longer matches the file" }
        assertEquals("FIRST\nsecond\nthird\n", document.text)

        edit(document) { document.replaceString(0, 5, "first") }
        FileDocumentManager.getInstance().saveAllDocuments()
        val file = FileDocumentManager.getInstance().getFile(document)!!
        WriteAction.run<Throwable> { file.isWritable = false }
        try {
            service.applyFix(1)
            until("no read-only reason") { service.placed.value!!.problem == 1 to "This file is read-only, so the fix wasn't applied" }
            assertEquals("first\nsecond\nthird\n", document.text)
        } finally {
            WriteAction.run<Throwable> { file.isWritable = true }
        }
    }

    fun `test Alt+Enter offers the fix on its own lines only`() {
        val (_, document) = reviewed()
        val fix = ApplyFixIntention()
        val psi = PsiDocumentManager.getInstance(project).getPsiFile(document)!!
        fun offeredAt(line: Int): Boolean {
            editor().caretModel.moveToOffset(document.getLineStartOffset(line))
            return fix.isAvailable(project, editor(), psi)
        }
        assertEquals("Apply Codzee fix", fix.text)
        assertFalse(offeredAt(2))
        assertTrue(offeredAt(1))
        fix.invoke(project, editor(), psi)
        until("fix missing") { document.text == "first\nsecond  # fixed by Codzee\nthird\n" }
        assertFalse(offeredAt(1))
        assertTrue(offeredAt(0))
        assertTrue(IntentionManager.getInstance().availableIntentions.any { it.familyName == "Apply Codzee fix" })
    }

    fun `test a finding can't reach a file outside the repository`() {
        val (service, _) = reviewed()
        val review = service.controller.state.value.review!!
        val outside = work.resolveSibling("outside.txt").also { it.writeText("x\n") }
        val linked = runCatching { Files.createSymbolicLink(work.resolve("link.txt"), outside) }.isSuccess
        assertNotNull(service.fileOf(review, "a.txt"))
        assertNull(service.fileOf(review, "../outside.txt"))
        if (linked) assertNull(service.fileOf(review, "link.txt"))
    }

    fun `test unsaved text is reviewed, findings follow the file, and signing out removes them`() {
        val (service, document) = reviewed()
        assertEquals("first\nsecond\nthird\n", service.controller.state.value.review!!.sent["a.txt"])
        assertEquals(7, codzee.used)
        until("not highlighted") { marks(document) == 3 }

        edit(document) { document.insertString(0, "new line\n") }
        until("still highlighted") { marks(document) == 0 }
        assertTrue(service.placed.value!!.findings.all { it.outOfDate })

        edit(document) { document.deleteString(0, "new line\n".length) }
        until("highlights did not come back") { marks(document) == 3 }

        CodzeeAccountService.getInstance().controller.signOut()
        until("findings still there") { service.placed.value == null && marks(document) == 0 }
        assertFalse(ReviewMemoryService().consented)
    }
}
