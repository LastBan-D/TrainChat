package dev.trainchat.media

import androidx.annotation.VisibleForTesting
import kotlin.math.abs

/**
 * Гасит «эхо»: когда мы применяем команду собеседника, локальные слушатели
 * плеера не должны отправить эту же команду обратно.
 *
 * Важно сверять не только время, но и позицию. Иначе метка, выставленная
 * на каждом тике синхронизации, перехватывала бы обычную перемотку
 * пользователя — команда SEEK просто не уходила на хост.
 */
object RemoteControlGuard {

    private const val SUPPRESS_WINDOW_NANOS = 800_000_000L
    private const val POSITION_TOLERANCE_MS = 1_500L

    @Volatile
    private var suppressUntilNanos: Long = 0L

    @Volatile
    private var expectedPositionMs: Long = -1L

    /** @param positionMs позиция, которую мы только что применили удалённо. */
    fun markRemoteChange(positionMs: Long) {
        expectedPositionMs = positionMs
        suppressUntilNanos = System.nanoTime() + SUPPRESS_WINDOW_NANOS
    }

    /**
     * @param positionMs позиция события; null — проверка только по времени.
     */
    fun shouldSuppress(positionMs: Long? = null): Boolean {
        if (System.nanoTime() >= suppressUntilNanos) return false
        val expected = expectedPositionMs
        if (positionMs == null || expected < 0) return true
        return abs(positionMs - expected) <= POSITION_TOLERANCE_MS
    }

    /** Сброс состояния между тестами: в приложении окно подавления живёт до таймаута. */
    @VisibleForTesting
    fun clear() {
        suppressUntilNanos = 0L
        expectedPositionMs = -1L
    }
}
