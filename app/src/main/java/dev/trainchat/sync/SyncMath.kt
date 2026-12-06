package dev.trainchat.sync

import kotlin.math.abs

/**
 * Оценка смещения часов собеседника по алгоритму Кристиана.
 *
 * ```
 * guest: t0 ── ping ──► host: t1
 * guest: t3 ◄─ pong ─── host: t2
 * offset = ((t1 − t0) + (t2 − t3)) / 2
 * ```
 *
 * Берётся медиана последних замеров: одна медленная доставка не сдвинет оценку.
 */
class ClockOffsetEstimator(private val windowSize: Int = 8) {

    private val samples = ArrayDeque<Long>()

    fun add(offsetNanos: Long) {
        samples.addLast(offsetNanos)
        while (samples.size > windowSize) samples.removeFirst()
    }

    /** @return смещение в наносекундах либо null, если замеров ещё нет. */
    fun offsetNanos(): Long? {
        if (samples.isEmpty()) return null
        val sorted = samples.sorted()
        return sorted[sorted.size / 2]
    }

    fun sampleCount(): Int = samples.size

    fun reset() = samples.clear()
}

/** Что делать с плеером при расхождении позиций. */
sealed interface DriftDecision {
    data object Keep : DriftDecision
    data class AdjustSpeed(val speed: Double) : DriftDecision
    data object Seek : DriftDecision
}

/**
 * Политика коррекции: маленькое расхождение игнорируем, среднее лечим
 * изменением скорости, большое — перемоткой.
 */
class DriftController(
    private val deadZoneMs: Long = 40,
    private val seekThresholdMs: Long = 300,
    private val maxSpeedDelta: Double = 0.05,
) {

    fun decide(errorMs: Long): DriftDecision = when {
        abs(errorMs) < deadZoneMs -> DriftDecision.Keep
        abs(errorMs) > seekThresholdMs -> DriftDecision.Seek
        else -> DriftDecision.AdjustSpeed(
            speed = 1.0 + (errorMs.toDouble() / 4000.0).coerceIn(-maxSpeedDelta, maxSpeedDelta),
        )
    }
}
