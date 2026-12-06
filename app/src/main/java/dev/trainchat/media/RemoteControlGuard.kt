package dev.trainchat.media

/**
 * Гасит «эхо»: когда мы применяем команду собеседника, локальные слушатели
 * плеера не должны отправить эту же команду обратно.
 */
object RemoteControlGuard {

    @Volatile
    private var suppressUntilNanos: Long = 0L

    fun markRemoteChange() {
        suppressUntilNanos = System.nanoTime() + 800_000_000L
    }

    fun shouldSuppress(): Boolean = System.nanoTime() < suppressUntilNanos
}
