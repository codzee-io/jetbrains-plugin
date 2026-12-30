package io.codzee.review.ui

import com.intellij.ide.BrowserUtil
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.DialogWrapper
import com.intellij.ui.components.ActionLink
import com.intellij.ui.components.panels.VerticalLayout
import com.intellij.util.ui.JBUI
import java.awt.Dimension
import javax.swing.JComponent
import javax.swing.JPanel

const val CONSENT_TEXT =
    "Codzee receives your changes, the full contents of the changed files (including new files git doesn't track yet), " +
        "and the repository address without any password. Codzee and its AI provider use them for the review. " +
        "Files that look like secrets are not sent. Each review uses 1 of your monthly editor reviews."

/** Asked before anything is sent for the first time. */
class ConsentDialog(project: Project) : DialogWrapper(project) {
    init {
        title = "Send Your Changes to Codzee?"
        setOKButtonText("Send and Review")
        init()
    }

    override fun createCenterPanel(): JComponent = JPanel(VerticalLayout(JBUI.scale(12))).apply {
        add(plainText(CONSENT_TEXT).apply {
            columns = 48
            size = Dimension(JBUI.scale(460), Short.MAX_VALUE.toInt())
            preferredSize = Dimension(JBUI.scale(460), preferredSize.height)
        })
        add(ActionLink("Privacy policy") { BrowserUtil.browse("https://www.codzee.io/privacy") })
    }
}
