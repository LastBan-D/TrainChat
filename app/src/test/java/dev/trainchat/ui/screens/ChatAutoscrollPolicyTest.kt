package dev.trainchat.ui.screens

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ChatAutoscrollPolicyTest {

    @Test
    fun `empty list is never scrolled`() {
        assertFalse(ChatAutoscrollPolicy.shouldScroll(0, followBottom = true))
    }

    @Test
    fun `follows bottom only while flag is set`() {
        assertTrue(ChatAutoscrollPolicy.shouldScroll(3, followBottom = true))
        assertFalse(ChatAutoscrollPolicy.shouldScroll(3, followBottom = false))
    }

    @Test
    fun `drag to the very bottom resumes following`() {
        assertTrue(ChatAutoscrollPolicy.followBottomAfterDrag(canScrollForward = false))
        assertFalse(ChatAutoscrollPolicy.followBottomAfterDrag(canScrollForward = true))
    }
}
