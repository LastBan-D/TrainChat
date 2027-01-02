package dev.trainchat.diag

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TransferProbeTest {
    @Test
    fun `probe is inert until installed and reports only phase size and interval`() {
        assertNull(TransferProbe.begin())
        val samples = mutableListOf<Triple<TransferProbe.Phase, Int, Long>>()
        try {
            TransferProbe.sink = { phase, bytes, nanos -> samples += Triple(phase, bytes, nanos) }
            TransferProbe.end(TransferProbe.Phase.ENCODE, 8_000, TransferProbe.begin())
            assertEquals(1, samples.size)
            assertEquals(TransferProbe.Phase.ENCODE, samples.single().first)
            assertEquals(8_000, samples.single().second)
            assertTrue(samples.single().third >= 0)
            TransferProbe.end(TransferProbe.Phase.DECODE, 1, null)
            assertEquals(1, samples.size)
        } finally {
            TransferProbe.sink = null
        }
        assertNull(TransferProbe.begin())
    }

    @Test
    fun `probe consumer failure or removal does not affect transfer`() {
        try {
            TransferProbe.sink = { _, _, _ -> error("probe failure") }
            val started = TransferProbe.begin()
            TransferProbe.end(TransferProbe.Phase.SEAL, 4, started)
            TransferProbe.sink = null
            TransferProbe.end(TransferProbe.Phase.SEAL, 4, started)
            assertNull(TransferProbe.begin())
        } finally {
            TransferProbe.sink = null
        }
    }
}
