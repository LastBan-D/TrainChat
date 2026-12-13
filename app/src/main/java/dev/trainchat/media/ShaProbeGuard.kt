package dev.trainchat.media

/**
 * Набор URI, для которых уже идёт фоновый расчёт SHA-256. Второй такой же
 * расчёт не запускаем: для большого/облачного файла это лишнее полное чтение.
 */
class ShaProbeGuard {

    private val active = mutableMapOf<String, Boolean>()

    /** true — расчёт запущен этим вызовом; false — уже идёт другой. */
    @Synchronized
    fun tryStart(uri: String): Boolean = active.putIfAbsent(uri, true) == null

    /** Содержимое файла изменилось. Старое чтение ещё идёт, но его результат отброшен. */
    @Synchronized
    fun invalidate(uri: String) {
        active.replace(uri, false)
    }

    @Synchronized
    fun isValid(uri: String): Boolean = active[uri] == true

    @Synchronized
    fun finish(uri: String) {
        active.remove(uri)
    }

    @Synchronized
    fun isActive(uri: String): Boolean = active.containsKey(uri)
}
