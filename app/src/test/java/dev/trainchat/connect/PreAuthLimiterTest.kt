package dev.trainchat.connect

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Лимит соединений до аутентификаии: проверяем без реальных сокетов,
 * что один клиент не может занять всю комнату.
 */
class PreAuthLimiterTest {

    @Test
    fun `total limit rejects the extra connection`() {
        val limiter = PreAuthLimiter(maxTotal = 4, maxPerIp = 4)
        assertTrue(limiter.tryAcquire("10.0.0.1"))
        assertTrue(limiter.tryAcquire("10.0.0.2"))
        assertTrue(limiter.tryAcquire("10.0.0.3"))
        assertTrue(limiter.tryAcquire("10.0.0.4"))
        assertFalse("пятое соединение отклоняется", limiter.tryAcquire("10.0.0.5"))
        assertEquals(4, limiter.activeCount())
    }

    @Test
    fun `one address cannot take all the slots`() {
        val limiter = PreAuthLimiter(maxTotal = 4, maxPerIp = 2)
        assertTrue(limiter.tryAcquire("10.0.0.1"))
        assertTrue(limiter.tryAcquire("10.0.0.1"))
        assertFalse("третье с того же адреса отклоняется", limiter.tryAcquire("10.0.0.1"))
        // Свободные слоты остаются для других адресов.
        assertTrue(limiter.tryAcquire("10.0.0.2"))
        assertTrue(limiter.tryAcquire("10.0.0.3"))
        assertFalse(limiter.tryAcquire("10.0.0.4"))
    }

    @Test
    fun `release frees the slot for a new connection`() {
        val limiter = PreAuthLimiter(maxTotal = 2, maxPerIp = 2)
        assertTrue(limiter.tryAcquire("10.0.0.1"))
        assertTrue(limiter.tryAcquire("10.0.0.1"))
        assertFalse(limiter.tryAcquire("10.0.0.2"))

        limiter.release("10.0.0.1")
        assertEquals(1, limiter.activeCount())
        assertEquals(1, limiter.activeFor("10.0.0.1"))
        assertTrue("после рукопожатия слот снова доступен", limiter.tryAcquire("10.0.0.2"))
    }

    @Test
    fun `double release does not corrupt the counters`() {
        val limiter = PreAuthLimiter(maxTotal = 2, maxPerIp = 2)
        assertTrue(limiter.tryAcquire("10.0.0.1"))
        limiter.release("10.0.0.1")
        limiter.release("10.0.0.1")
        limiter.release(null)
        assertEquals(0, limiter.activeCount())
        assertEquals(0, limiter.activeFor("10.0.0.1"))
        assertTrue(limiter.tryAcquire("10.0.0.1"))
    }

    @Test
    fun `reset clears leaked pre-auth slots between hosting attempts`() {
        val limiter = PreAuthLimiter(maxTotal = 1, maxPerIp = 1)
        assertTrue(limiter.tryAcquire("10.0.0.1"))
        assertFalse(limiter.tryAcquire("10.0.0.2"))
        limiter.reset()
        assertEquals(0, limiter.activeCount())
        assertEquals(0, limiter.activeFor("10.0.0.1"))
        assertTrue(limiter.tryAcquire("10.0.0.2"))
    }

    @Test
    fun `unknown addresses are grouped together`() {
        val limiter = PreAuthLimiter(maxTotal = 4, maxPerIp = 2)
        assertTrue(limiter.tryAcquire(null))
        assertTrue(limiter.tryAcquire(null))
        assertFalse("адрес неизвестен — группируем, а не даём бесконечный лимит", limiter.tryAcquire(null))
    }
}
