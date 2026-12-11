package dev.trainchat.media

/**
 * Токены picker-probe по URI. Повторный выбор фильма A после B не должен
 * отменять уже идущий SHA-256 для A: токен сравнивается только с последним
 * probe того же URI. Повторный picker того же URI начинает новый probe
 * и делает старый результат неактуальным.
 */
class MovieProbeTokens {

    private var counter = 0L
    private val tokens = mutableMapOf<String, Long>()

    @Synchronized
    fun next(uri: String): Long {
        // Общий счётчик не переиспользует номера после очистки записи:
        // иначе старый токен мог бы совпасть с новым probe того же URI.
        counter += 1
        tokens[uri] = counter
        return counter
    }

    @Synchronized
    fun isCurrent(uri: String, token: Long): Boolean = tokens[uri] == token

    /** Идёт ли сейчас probe этого URI (любой токен). */
    @Synchronized
    fun isActive(uri: String): Boolean = tokens.containsKey(uri)

    /** Завершить актуальный probe и не держать URI в памяти процесса. */
    @Synchronized
    fun finish(uri: String, token: Long) {
        if (tokens[uri] == token) tokens.remove(uri)
    }
}
