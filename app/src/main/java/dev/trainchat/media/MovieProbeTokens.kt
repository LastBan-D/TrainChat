package dev.trainchat.media

/**
 * Токены picker-probe по URI. Повторный выбор фильма A после B не должен
 * отменять уже идущий SHA-256 для A: токен сравнивается только с последним
 * probe того же URI. Повторный picker того же URI начинает новый probe
 * и делает старый результат неактуальным.
 */
class MovieProbeTokens {

    private val tokens = mutableMapOf<String, Long>()

    fun next(uri: String): Long {
        val token = (tokens[uri] ?: 0L) + 1
        tokens[uri] = token
        return token
    }

    fun isCurrent(uri: String, token: Long): Boolean = tokens[uri] == token
}
