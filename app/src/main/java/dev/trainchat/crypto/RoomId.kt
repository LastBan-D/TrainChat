package dev.trainchat.crypto

import java.security.MessageDigest

/**
 * Идентификатор комнаты для скоупинга чата.
 *
 * Выводится из PSK: у хоста и гостя одной комнаты он одинаковый, у разных
 * комнат — разный. Сам PSK в идентификатор не попадает: только первые
 * 4 байта SHA-256, восстановить ключ по ним нельзя.
 *
 * Длина намеренно оставлена 4 байтам (8 hex): этот же идентификатор хранится
 * в файле истории и должен совпадать после обновления, иначе история
 * предыдущей версии перестанет открываться. 32 бита достаточно: комнат
 * у пользователя единицы, а идентификатор не является границей безопасности.
 */
object RoomId {

    private const val ID_BYTES = 4

    fun of(payload: PairingPayload): String = ofPsk(payload.psk())

    fun ofPsk(psk: ByteArray): String {
        require(psk.isNotEmpty()) { "пустой PSK" }
        val digest = MessageDigest.getInstance("SHA-256").digest(psk)
        return digest.take(ID_BYTES).joinToString(separator = "") {
            "%02x".format(it.toInt() and 0xFF)
        }
    }
}
