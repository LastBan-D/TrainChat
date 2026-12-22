package dev.trainchat.transport

import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * Задержка перед переподключением: 1 / 2 / 4 / 8 секунд и дальше по 8.
 * Растёт, чтобы не будить радио каждую секунду, и сбрасывается после успеха.
 */
open class BackoffPolicy(
    private val initial: Duration = 1.seconds,
    private val maximum: Duration = 8.seconds,
) {
    open fun delayFor(attempt: Int): Duration {
        val factor = 1L shl (attempt - 1).coerceIn(0, 10)
        return (initial * factor.toInt()).coerceAtMost(maximum)
    }
}
