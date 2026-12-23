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
    private val activeByIp = mutableMapOf<String, Int>()
    private var activeTotal = 0

    /**
     * Занять слот подключения с адреса [ip].
     * @return false, если общий или лимит на адрес исчерпан.
     */
    @Synchronized
    fun tryAcquire(ip: String?): Boolean {
        val key = ip ?: UNKNOWN_IP
        val current = activeByIp[key] ?: 0
        if (activeTotal >= maxTotal) return false
        if (current >= maxPerIp) return false
        activeByIp[key] = current + 1
        activeTotal++
        return true
    }

    /** Освободить слот, взятый [tryAcquire]. Повторный вызов безопасен. */
    @Synchronized
    fun release(ip: String?) {
        val key = ip ?: UNKNOWN_IP
        val current = activeByIp[key] ?: return
        if (current <= 1) {
            activeByIp.remove(key)
        } else {
            activeByIp[key] = current - 1
        }
        activeTotal = (activeTotal - 1).coerceAtLeast(0)
    }

    @Synchronized
    fun activeCount(): Int = activeTotal

    @Synchronized
    fun activeFor(ip: String?): Int = activeByIp[ip ?: UNKNOWN_IP] ?: 0

    /** Сброс счётчиков при завершении/перезапуске хостинга (disconnect/reset). */
    @Synchronized
    fun reset() {
        activeByIp.clear()
        activeTotal = 0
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
