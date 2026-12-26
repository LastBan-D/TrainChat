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

    /** Вид события плеера: у каждого свой одноразовый токен подавления. */
    enum class Kind { PLAY_STATE, SEEK }

    private const val SUPPRESS_WINDOW_NANOS = 800_000_000L
    private const val POSITION_TOLERANCE_MS = 1_500L

    @Volatile
    private var playSuppressUntilNanos: Long = 0L

    @Volatile
    private var seekSuppressUntilNanos: Long = 0L

    @Volatile
    private var playExpectedPositionMs: Long = -1L

    @Volatile
    private var seekExpectedPositionMs: Long = -1L

    /** Подменяемые часы для тестов без Thread.sleep. */
    @VisibleForTesting
    var nanoTimeProvider: () -> Long = { System.nanoTime() }

    /** @param positionMs позиция, которую мы только что применили удалённо. */
    fun markRemoteChange(positionMs: Long, kind: Kind = Kind.SEEK) {
        val until = nanoTimeProvider() + SUPPRESS_WINDOW_NANOS
        when (kind) {
            Kind.PLAY_STATE -> {
                playExpectedPositionMs = positionMs
                playSuppressUntilNanos = until
            }
            Kind.SEEK -> {
                seekExpectedPositionMs = positionMs
                seekSuppressUntilNanos = until
            }
        }
    }

    /**
     * Токены раздельны по [kind]: одно удалённое применение может дать два события
     * (playState + seek), и каждое гасится своим токеном. Токен одноразовый —
     * собственная перемотка пользователя в пределах ±1,5 с от удалённой позиции
     * в том же окне не теряется.
     *
     * @param positionMs позиция события; null — проверка только по времени.
     */
    fun shouldSuppress(positionMs: Long? = null, kind: Kind = Kind.SEEK): Boolean {
        val until = if (kind == Kind.PLAY_STATE) playSuppressUntilNanos else seekSuppressUntilNanos
        if (nanoTimeProvider() >= until) return false
        val expected = if (kind == Kind.PLAY_STATE) playExpectedPositionMs else seekExpectedPositionMs
        val suppress = positionMs == null ||
            expected < 0 ||
            abs(positionMs - expected) <= POSITION_TOLERANCE_MS
        if (suppress) {
            when (kind) {
                Kind.PLAY_STATE -> {
                    playSuppressUntilNanos = 0L
                    playExpectedPositionMs = -1L
                }
                Kind.SEEK -> {
                    seekSuppressUntilNanos = 0L
                    seekExpectedPositionMs = -1L
                }
            }
        }
        return suppress
    }

    /** Сброс состояния между тестами: в приложении окно подавления живёт до таймаута. */
    @VisibleForTesting
    fun clear() {
        playSuppressUntilNanos = 0L
        seekSuppressUntilNanos = 0L
        playExpectedPositionMs = -1L
        seekExpectedPositionMs = -1L
        nanoTimeProvider = { System.nanoTime() }
    }
}
