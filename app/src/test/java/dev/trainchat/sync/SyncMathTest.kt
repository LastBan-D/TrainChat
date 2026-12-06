package dev.trainchat.sync

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SyncMathTest {

    @Test
    fun `median ignores single slow sample`() {
        val estimator = ClockOffsetEstimator(windowSize = 5)
        repeat(4) { estimator.add(10_000_000L) }
        estimator.add(90_000_000L)

        assertEquals(10_000_000L, estimator.offsetNanos())
    }

    @Test
    fun `window keeps only recent samples`() {
        val estimator = ClockOffsetEstimator(windowSize = 3)
        estimator.add(1)
        estimator.add(2)
        estimator.add(3)
        assertTrue(estimator.sampleCount() == 3)

        estimator.add(4)

        assertEquals(3, estimator.sampleCount())
    }

    @Test
    fun `no samples means no offset`() {
        assertEquals(null, ClockOffsetEstimator().offsetNanos())
    }

    @Test
    fun `small error is ignored`() {
        assertEquals(DriftDecision.Keep, DriftController().decide(30))
    }

    @Test
    fun `medium error adjusts speed`() {
        val decision = DriftController().decide(120)

        assertTrue(decision is DriftDecision.AdjustSpeed)
        val speed = (decision as DriftDecision.AdjustSpeed).speed
        assertTrue("speed=$speed", speed > 1.0 && speed < 1.05)
    }

    @Test
    fun `large error causes seek`() {
        assertEquals(DriftDecision.Seek, DriftController().decide(-800))
    }

    @Test
    fun `speed correction is clamped`() {
        val decision = DriftController(seekThresholdMs = 10_000).decide(9_000)

        val speed = (decision as DriftDecision.AdjustSpeed).speed
        assertTrue(speed <= 1.05)
    }
}
