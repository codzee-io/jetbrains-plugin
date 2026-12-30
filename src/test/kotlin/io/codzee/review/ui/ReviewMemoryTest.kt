package io.codzee.review.ui

import com.intellij.testFramework.fixtures.BasePlatformTestCase
import com.intellij.util.xmlb.XmlSerializer
import com.intellij.openapi.util.JDOMUtil
import io.codzee.review.api.Scope
import io.codzee.review.review.ReviewMemoryService
import io.codzee.review.review.SavedReview
import io.codzee.review.review.forgetConsent
import java.nio.file.Path

class ReviewMemoryTest : BasePlatformTestCase() {
    fun `test what is saved comes back, and is only ids, hashes, scope and time`() {
        val root = Path.of("/work/my-app")
        val memory = ReviewMemoryService()
        val review = SavedReview("rev_1", "ab".repeat(32), Scope.COMMITTED, 5, mapOf("a.txt" to "cd".repeat(32), "gone.txt" to null))
        memory.save(root, review)
        memory.setScope(root, Scope.UNCOMMITTED)
        val xml = XmlSerializer.serialize(memory.state)
        assertFalse(JDOMUtil.write(xml).contains("finding"))

        val again = ReviewMemoryService().apply { loadState(XmlSerializer.deserialize(xml, ReviewMemoryService.Stored::class.java)) }
        assertEquals(review, again.last(root))
        assertEquals(Scope.UNCOMMITTED, again.scope(root))
        assertEquals(Scope.ALL, again.scope(Path.of("/other")))
        again.forget()
        assertNull(again.last(root))
    }

    fun `test consent is remembered until it is forgotten`() {
        val memory = ReviewMemoryService()
        memory.consented = true
        assertTrue(ReviewMemoryService().consented)
        forgetConsent()
        assertFalse(memory.consented)
    }
}
