package dev.trainchat.transport

import kotlin.time.Duration.Companion.seconds
import org.junit.Assert.assertEquals
import org.junit.Test

class BackoffPolicyTest {

    @Test
    fun `grows exponentially`() {
        val policy = BackoffPolicy()

        assertEquals(1.seconds, policy.delayFor(1))
        assertEquals(2.seconds, policy.delayFor(2))
        assertEquals(4.seconds, policy.delayFor(3))
        assertEquals(8.seconds, policy.delayFor(4))
    }

    @Test
    fun `caps at maximum`() {
        val policy = BackoffPolicy()

        assertEquals(8.seconds, policy.delayFor(10))
    }

    @Test
    fun `first attempt waits one second`() {
        val policy = BackoffPolicy()

        assertEquals(1.seconds, policy.delayFor(0))
    }
}
