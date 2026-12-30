package io.codzee.review.ui

import com.intellij.ide.plugins.PluginManagerCore
import com.intellij.openapi.extensions.PluginId
import com.intellij.openapi.wm.ToolWindowEP
import com.intellij.testFramework.fixtures.BasePlatformTestCase

class CodzeeToolWindowTest : BasePlatformTestCase() {
    fun `test the plugin loads under its permanent id`() {
        val plugin = PluginManagerCore.getPlugin(PluginId.getId("io.codzee.jetbrains"))
        assertNotNull(plugin)
        assertEquals("Codzee", plugin!!.name)
    }

    fun `test the Codzee window is registered on the right`() {
        val window = ToolWindowEP.EP_NAME.extensionList.singleOrNull { it.id == "Codzee" }
        assertNotNull("no Codzee tool window", window)
        assertEquals("right", window!!.anchor)
        assertEquals(CodzeeToolWindowFactory::class.java.name, window.factoryClass)
    }
}
