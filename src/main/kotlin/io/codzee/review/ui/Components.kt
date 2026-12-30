package io.codzee.review.ui

import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBTextArea
import com.intellij.ui.components.panels.HorizontalLayout
import com.intellij.ui.components.panels.VerticalLayout
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import java.awt.Dimension
import java.awt.Rectangle
import javax.swing.JButton
import javax.swing.JComponent
import javax.swing.JPanel
import javax.swing.Scrollable

/** A one-line label that never reads its text as HTML: names and findings are untrusted. */
fun plainLabel(text: String): JBLabel = JBLabel().apply {
    putClientProperty("html.disable", true)
    this.text = text
}

/** Text that wraps and can be selected, never read as HTML. */
fun plainText(text: String): JBTextArea = JBTextArea(text).apply {
    isEditable = false
    lineWrap = true
    wrapStyleWord = true
    isOpaque = false
    font = UIUtil.getLabelFont()
    border = JBUI.Borders.empty()
    // Tab moves on to the next control instead of typing a tab.
    setFocusTraversalKeys(java.awt.KeyboardFocusManager.FORWARD_TRAVERSAL_KEYS, null)
    setFocusTraversalKeys(java.awt.KeyboardFocusManager.BACKWARD_TRAVERSAL_KEYS, null)
}

fun button(text: String, action: () -> Unit): JButton = JButton(text).apply { addActionListener { action() } }

fun row(vararg parts: JComponent): JPanel = JPanel(HorizontalLayout(JBUI.scale(6))).apply {
    isOpaque = false
    parts.forEach(::add)
}

/** A column as wide as the window, so long text wraps instead of scrolling sideways. */
class Column : JPanel(VerticalLayout(JBUI.scale(10))), Scrollable {
    init {
        border = JBUI.Borders.empty(12)
    }

    override fun getPreferredScrollableViewportSize(): Dimension = preferredSize
    override fun getScrollableUnitIncrement(visible: Rectangle, orientation: Int, direction: Int) = JBUI.scale(16)
    override fun getScrollableBlockIncrement(visible: Rectangle, orientation: Int, direction: Int) = visible.height
    override fun getScrollableTracksViewportWidth() = true
    override fun getScrollableTracksViewportHeight() = false
}
