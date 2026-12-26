package dev.trainchat.connect

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * Лимит соединений до аутентификации: проверяем без реальных сокетов,
 * что один клиент не может занять всю комнату.
 */
class PreAuthLimiterTest {

    @Test
    fun `total limit rejects the extra connection`() {
        val limiter = PreAuthLimiter(maxTotal = 4, maxPerIp = 4)
        assertNotNull(limiter.tryAcquire("10.0.0.1"))
        assertNotNull(limiter.tryAcquire("10.0.0.2"))
        assertNotNull(limiter.tryAcquire("10.0.0.3"))
        assertNotNull(limiter.tryAcquire("10.0.0.4"))
        assertNull("пятое соединение отклоняется", limiter.tryAcquire("10.0.0.5"))
        assertEquals(4, limiter.activeCount())
    }

    @Test
    fun `one address cannot take all the slots`() {
        val limiter = PreAuthLimiter(maxTotal = 4, maxPerIp = 2)
        assertNotNull(limiter.tryAcquire("10.0.0.1"))
        assertNotNull(limiter.tryAcquire("10.0.0.1"))
        assertNull("третье с того же адреса отклоняется", limiter.tryAcquire("10.0.0.1"))
        // Свободные слоты остаются для других адресов.
        assertNotNull(limiter.tryAcquire("10.0.0.2"))
        assertNotNull(limiter.tryAcquire("10.0.0.3"))
        assertNull(limiter.tryAcquire("10.0.0.4"))
    }

    @Test
    fun `release frees the slot for a new connection`() {
        val limiter = PreAuthLimiter(maxTotal = 2, maxPerIp = 2)
        val first = checkNotNull(limiter.tryAcquire("10.0.0.1"))
        assertNotNull(limiter.tryAcquire("10.0.0.1"))
        assertNull(limiter.tryAcquire("10.0.0.2"))

        limiter.release(first)
        assertEquals(1, limiter.activeCount())
        assertEquals(1, limiter.activeFor("10.0.0.1"))
        assertNotNull("после рукопожатия слот снова доступен", limiter.tryAcquire("10.0.0.2"))
    }

    @Test
    fun `double release does not corrupt the counters`() {
        val limiter = PreAuthLimiter(maxTotal = 2, maxPerIp = 2)
        val first = checkNotNull(limiter.tryAcquire("10.0.0.1"))
        val second = checkNotNull(limiter.tryAcquire("10.0.0.1"))
        limiter.release(first)
        limiter.release(first)
        assertEquals(1, limiter.activeCount())
        assertEquals(1, limiter.activeFor("10.0.0.1"))
        limiter.release(second)
        assertEquals(0, limiter.activeCount())
    }

    @Test
    fun `reset clears leaked pre-auth slots between hosting attempts`() {
        val limiter = PreAuthLimiter(maxTotal = 1, maxPerIp = 1)
        val old = checkNotNull(limiter.tryAcquire("10.0.0.1"))
        assertNull(limiter.tryAcquire("10.0.0.2"))
        limiter.reset()
        assertEquals(0, limiter.activeCount())
        assertEquals(0, limiter.activeFor("10.0.0.1"))
        assertNotNull(limiter.tryAcquire("10.0.0.1"))
        limiter.release(old)
        assertEquals(1, limiter.activeFor("10.0.0.1"))
        assertNull(limiter.tryAcquire("10.0.0.2"))
    }

    @Test
    fun `unknown addresses are grouped together`() {
        val limiter = PreAuthLimiter(maxTotal = 4, maxPerIp = 2)
        assertNotNull(limiter.tryAcquire(null))
        assertNotNull(limiter.tryAcquire(null))
        assertNull("адрес неизвестен — группируем, а не даём бесконечный лимит", limiter.tryAcquire(null))
    }
}
