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

    private data class Sample(val offset: Long, val uncertainty: Long?)

    private val samples = ArrayDeque<Sample>()

    @Synchronized
    fun add(offsetNanos: Long, uncertaintyNanos: Long? = null) {
        samples.addLast(Sample(offsetNanos, uncertaintyNanos))
        while (samples.size > windowSize) samples.removeFirst()
    }

    /** @return смещение в наносекундах либо null, если замеров ещё нет. */
    fun offsetNanos(): Long? = medianSample()?.offset

    /** Bound from the same observation as the median, not a separate RTT average. */
    fun uncertaintyNanos(): Long? = medianSample()?.uncertainty

    @Synchronized
    private fun medianSample(): Sample? {
        if (samples.isEmpty()) return null
        val sorted = samples.sortedBy { it.offset }
        return sorted[sorted.size / 2]
    }

    @Synchronized
    fun sampleCount(): Int = samples.size

    @Synchronized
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
    /**
     * Порог мгновенной перемотки. По трассе 14.12 расхождение после старта и
     * перемотки — 150–430 мс, а подстройка скоростью закрывает не больше
     * 30 мс/с при пороге 120 мс. Прежний порог 300 мс оставлял плеер вне допуска 100 мс больше пяти
     * секунд. Перемотка на 0,12–0,3 с выглядит как пропуск нескольких кадров
     * и заканчивает догон за один цикл.
     */
    private val seekThresholdMs: Long = 120,
    // At 120 ms the proportional correction reaches 3%. The 5% cap applies to wider seek thresholds.
    private val maxSpeedDelta: Double = 0.05,
) {

    fun decide(errorMs: Long): DriftDecision = when {
        errorMs == Long.MIN_VALUE -> DriftDecision.Seek
        abs(errorMs) < deadZoneMs -> DriftDecision.Keep
        abs(errorMs) > seekThresholdMs -> DriftDecision.Seek
        else -> DriftDecision.AdjustSpeed(
            speed = 1.0 + (errorMs.toDouble() / SPEED_CORRECTION_MS).coerceIn(-maxSpeedDelta, maxSpeedDelta),
        )
    }
}

// The proportional speed delta compensates the full measured error over this interval.
internal const val SPEED_CORRECTION_MS = 4_000L
