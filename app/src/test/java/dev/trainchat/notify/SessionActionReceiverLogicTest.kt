package dev.trainchat.notify

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Чистая проверка действия шторки без поднятия `AppGraph`.
 */
class SessionActionReceiverLogicTest {

    @Test
    fun `disconnect action calls callback once`() {
        var calls = 0
        val handled = handleSessionAction(SessionActionReceiver.ACTION_DISCONNECT) { calls++ }
        assertTrue(handled)
        assertTrue(calls == 1)
    }

    @Test
    fun `foreign action does not call callback`() {
        var calls = 0
        val handled = handleSessionAction("dev.trainchat.action.OTHER") { calls++ }
        assertFalse(handled)
        assertTrue(calls == 0)
    }

    @Test
    fun `null action does not call callback`() {
        var calls = 0
        val handled = handleSessionAction(null) { calls++ }
        assertFalse(handled)
        assertTrue(calls == 0)
    }
}
