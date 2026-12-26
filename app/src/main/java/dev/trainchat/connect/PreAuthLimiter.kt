package dev.trainchat.connect

/**
 * Лимит TCP-соединений до аутентификации.
 *
 * Хост принимает соединения раньше, чем проверяет PSK: без ограничений один
 * клиент из локальной сети занимал все слоты `MAX_CONCURRENT_SESSIONS` и
 * комната становилась недоступна для легальных гостей (DoS без знания PSK).
 *
 * Считаем только «незавершённые» соединения: слот занимается при приёме и
 * освобождается сразу после рукопожатия (успех или отказ), а не по окончании
 * всей сессии. Установленные гости учитываются отдельно в `peerJobs`.
 *
 * Класс чистый и синхронизированный: тестируется без реальных сокетов.
 */
internal class PreAuthLimiter(
    private val maxTotal: Int = MAX_TOTAL,
    private val maxPerIp: Int = MAX_PER_IP,
) {
    class Permit internal constructor(internal val address: String)

    private val active = mutableSetOf<Permit>()

    /** Returns a unique permit for this attempt, or null if either limit is exhausted. */
    @Synchronized
    fun tryAcquire(ip: String?): Permit? {
        val key = ip ?: UNKNOWN_IP
        if (active.size >= maxTotal || active.count { it.address == key } >= maxPerIp) return null
        return Permit(key).also { active.add(it) }
    }

    /** Освободить слот, взятый [tryAcquire]. Повторный вызов безопасен. */
    @Synchronized
    fun release(permit: Permit) {
        active.remove(permit)
    }

    @Synchronized
    fun activeCount(): Int = active.size

    @Synchronized
    fun activeFor(ip: String?): Int = active.count { it.address == (ip ?: UNKNOWN_IP) }

    /** Сброс счётчиков при завершении/перезапуске хостинга (disconnect/reset). */
    @Synchronized
    fun reset() {
        active.clear()
    }

    companion object {
        /**
         * Общий pre-auth лимит. Меньше MAX_CONCURRENT_SESSIONS (8): даже если
         * все слоты заняты молчащими клиентами, легальный гость дождётся
         * освобождения за секунды (первый кадр — 2 с), а не за 10.
         */
        const val MAX_TOTAL = 4

        /** На один адрес — не больше двух одновременных попыток. */
        const val MAX_PER_IP = 2

        private const val UNKNOWN_IP = "?"
    }
}
