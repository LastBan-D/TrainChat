package dev.trainchat.transport

import kotlin.time.Duration.Companion.seconds
import org.junit.Assert.assertEquals
import org.junit.Test

class BackoffPolicyCoverageTest {
    @Test
    fun `delayFor clamps non-positive attempts and honors custom bounds`() {
        val policy = BackoffPolicy(initial = 3.seconds, maximum = 10.seconds)

        assertEquals(3.seconds, policy.delayFor(0))
        assertEquals(3.seconds, policy.delayFor(-5))
        assertEquals(3.seconds, policy.delayFor(1))
        assertEquals(6.seconds, policy.delayFor(2))
        assertEquals(10.seconds, policy.delayFor(3))
        assertEquals(10.seconds, policy.delayFor(100))
    }
}
