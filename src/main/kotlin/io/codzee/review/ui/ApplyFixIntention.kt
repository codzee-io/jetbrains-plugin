package io.codzee.review.ui

import com.intellij.codeInsight.intention.IntentionAction
import com.intellij.codeInsight.intention.preview.IntentionPreviewInfo
import com.intellij.openapi.components.serviceIfCreated
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.project.DumbAware
import com.intellij.openapi.project.Project
import com.intellij.psi.PsiFile
import io.codzee.review.review.CodzeeReviewService

/** "Apply Codzee fix" in the Alt+Enter menu, on the lines of a finding whose suggested change still fits. */
class ApplyFixIntention : IntentionAction, DumbAware {
    override fun getText() = "Apply Codzee fix"
    override fun getFamilyName() = text
    override fun startInWriteAction() = false

    override fun isAvailable(project: Project, editor: Editor?, file: PsiFile?): Boolean = editor != null && fixAt(project, editor) != null

    override fun invoke(project: Project, editor: Editor?, file: PsiFile?) {
        val index = fixAt(project, editor ?: return) ?: return
        CodzeeReviewService.getInstance(project).applyFix(index)
    }

    override fun generatePreview(project: Project, editor: Editor, file: PsiFile): IntentionPreviewInfo = IntentionPreviewInfo.EMPTY

    private fun fixAt(project: Project, editor: Editor): Int? =
        project.serviceIfCreated<CodzeeReviewService>()?.fixAt(editor.document, editor.document.getLineNumber(editor.caretModel.offset))
}
