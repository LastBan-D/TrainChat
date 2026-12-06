package dev.trainchat.transport

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Проверяет, что два «виртуальных телефона» обмениваются кадрами так же,
 * как это будет происходить по Bluetooth.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class FakeLinkTest {

    @Test
    fun `frames travel in both directions`() = runTest {
        val pair = FakeLinkPair.create()

        pair.a.send("ping".toByteArray())
        val fromA = withTimeout(1_000) { pair.b.incoming.first() }

        pair.b.send("pong".toByteArray())
        val fromB = withTimeout(1_000) { pair.a.incoming.first() }

        assertArrayEquals("ping".toByteArray(), fromA)
        assertArrayEquals("pong".toByteArray(), fromB)
    }

    @Test
    fun `delayed delivery preserves order`() = runTest {
        val pair = FakeLinkPair.create(latencyMillis = 25)
        repeat(5) { index -> pair.a.send(byteArrayOf(index.toByte())) }

        val received = withTimeout(5_000) {
            pair.b.incoming.take(5).toList()
        }.map { it[0] }

        assertEquals(listOf(0.toByte(), 1, 2, 3, 4), received)
    }

    @Test
    fun `disconnect completes incoming flow`() = runTest {
        val pair = FakeLinkPair.create()

        pair.simulateDisconnect()

        val leftovers = withTimeout(1_000) { pair.a.incoming.toList() }
        assertTrue(leftovers.isEmpty())
    }
}
