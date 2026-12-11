package dev.trainchat.media

/**
 * Набор URI, для которых уже идёт фоновый расчёт SHA-256. Второй такой же
 * расчёт не запускаем: для большого/облачного файла это лишнее полное чтение.
 */
class ShaProbeGuard {

    private val active = mutableSetOf<String>()

    /** true — расчёт запущен этим вызовом; false — уже идёт другой. */
    @Synchronized
    fun tryStart(uri: String): Boolean = active.add(uri)

    @Synchronized
    fun finish(uri: String) {
        active.remove(uri)
    }

    @Synchronized
    fun isActive(uri: String): Boolean = uri in active
}
