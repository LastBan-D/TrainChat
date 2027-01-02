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
        assertEquals(3L, estimator.offsetNanos())
    }

    @Test
    fun `no samples means no offset`() {
        assertEquals(null, ClockOffsetEstimator().offsetNanos())
    }

    @Test
    fun `median offset and uncertainty come from the same sample`() {
        val estimator = ClockOffsetEstimator()
        assertEquals(null, estimator.uncertaintyNanos())
        estimator.add(20L, 100L)
        estimator.add(10L, 5L)
        estimator.add(30L, 500L)
        assertEquals(20L, estimator.offsetNanos())
        assertEquals(100L, estimator.uncertaintyNanos())
        estimator.reset()
        assertEquals(null, estimator.uncertaintyNanos())
    }

    @Test
    fun `small error is ignored`() {
        val controller = DriftController()
        for (sign in listOf(-1L, 1L)) {
            assertEquals(DriftDecision.Keep, controller.decide(sign * 39))
            assertTrue(controller.decide(sign * 40) is DriftDecision.AdjustSpeed)
            assertTrue(controller.decide(sign * 120) is DriftDecision.AdjustSpeed)
            assertEquals(DriftDecision.Seek, controller.decide(sign * 121))
        }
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
        assertEquals(DriftDecision.Seek, DriftController().decide(Long.MIN_VALUE))
        assertEquals(DriftDecision.Seek, DriftController().decide(Long.MAX_VALUE))
    }

    @Test
    fun `speed correction is clamped`() {
        val decision = DriftController(seekThresholdMs = 10_000).decide(9_000)

        val speed = (decision as DriftDecision.AdjustSpeed).speed
        assertEquals(1.05, speed, 0.000001)
        val slow = DriftController(seekThresholdMs = 10_000).decide(-9_000)
        assertEquals(0.95, (slow as DriftDecision.AdjustSpeed).speed, 0.000001)
    }
}
