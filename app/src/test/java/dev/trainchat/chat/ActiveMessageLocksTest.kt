package dev.trainchat.chat

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ActiveMessageLocksTest {
    @Test
    fun `same key waits different key progresses and cancelled waiter is released`() = runTest {
        val locks = ActiveMessageLocks<String>()
        val gate = CompletableDeferred<Unit>()
        val owner = async { locks.withLock("Aa") { gate.await() } }
        runCurrent()
        val cancelled = async { locks.withLock("Aa") { error("cancelled waiter executed") } }
        val follow = async { locks.withLock("Aa") { 2 } }
        val independent = async { locks.withLock("BB") { 3 } }
        runCurrent()
        assertFalse(follow.isCompleted)
        assertTrue(independent.isCompleted)
        assertEquals(3, independent.await())
        assertEquals(1, locks.activeCount())
        cancelled.cancelAndJoin()
        gate.complete(Unit)
        owner.await()
        assertEquals(2, follow.await())
        assertEquals(0, locks.activeCount())
    }

    @Test
    fun `exception releases entry`() = runTest {
        val locks = ActiveMessageLocks<String>()
        assertTrue(runCatching { locks.withLock("a") { error("failed") } }.isFailure)
        assertEquals(0, locks.activeCount())
        assertEquals(2, locks.withLock("a") { 2 })
        assertEquals(0, locks.activeCount())
    }
}
