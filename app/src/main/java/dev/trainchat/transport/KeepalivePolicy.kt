package dev.trainchat.transport

import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/** Насколько активно приложение прямо сейчас — влияет на частоту heartbeat. */
enum class Activity {
    /** Идёт фильм: связь критична, проверяем часто. */
    Playback,

    /** Пользователь переписывается. */
    Chat,

    /** Просто подключено, экран погашен. */
    Idle,
}

/**
 * Адаптивный интервал heartbeat.
 *
 * Смысл: в простое одно сообщение в минуту вместо десятков в секунду —
 * Bluetooth-радио не держат активным без причины.
 */
class KeepalivePolicy(
    private val playback: Duration = 2.seconds,
    private val chat: Duration = 10.seconds,
    private val idle: Duration = 60.seconds,
    private val disabled: Boolean = false,
) {
    fun interval(activity: Activity): Duration = when {
        disabled -> Duration.INFINITE
        activity == Activity.Playback -> playback
        activity == Activity.Chat -> chat
        else -> idle
    }

    companion object {
        /** Для тестов: heartbeat выключен, виртуальное время не крутится вечно. */
        val Disabled: KeepalivePolicy = KeepalivePolicy(disabled = true)
    }
}
