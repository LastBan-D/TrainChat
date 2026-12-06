package dev.trainchat.crypto

/**
 * Содержимое QR-кода для подключения по локальной сети.
 *
 * Формат: `3|Порт|PSK(base64)|Имя`.
 *
 * Wi-Fi-параметры в QR не входят: оба телефона должны быть в одной сети
 * (ручная точка доступа, роутер, вагонный Wi-Fi). Хост ищется автоматически
 * по UDP, поэтому адреса и SSID знать не нужно.
 */
data class PairingPayload(
    val port: Int,
    val pskBase64: String,
    val displayName: String,
    val version: Int = 3,
) {

    fun psk(): ByteArray = java.util.Base64.getDecoder().decode(pskBase64)

    /** Первые 4 байта ключа — для сверки «глазами», что QR прочитан верно. */
    fun fingerprint(): String = psk().copyOf(4).joinToString("") { "%02x".format(it) }

    fun encode(): String = listOf(version, port, pskBase64, displayName).joinToString(SEPARATOR)

    companion object {
        const val VERSION: Int = 3
        private const val SEPARATOR = "|"
        private const val PSK_SIZE = 32
        private const val MAX_NAME = 32
        const val DEFAULT_PORT: Int = 8988

        fun decode(text: String): PairingPayload {
            val parts = text.trim().split(SEPARATOR)
            require(parts.size == 4) { "ожидалось 4 поля, получено ${parts.size}" }

            val version = parts[0].toIntOrNull()
                ?: throw IllegalArgumentException("некорректная версия")
            require(version == VERSION) { "неподдерживаемая версия QR: $version" }

            val port = parts[1].toIntOrNull()
                ?: throw IllegalArgumentException("некорректный порт")
            require(port in 1024..65535) { "недопустимый порт: $port" }

            val pskBytes = runCatching { java.util.Base64.getDecoder().decode(parts[2]) }
                .getOrElse { throw IllegalArgumentException("PSK не декодируется") }
            require(pskBytes.size == PSK_SIZE) { "PSK должен быть $PSK_SIZE байт" }

            val name = parts[3]
            require(name.isNotBlank() && name.length <= MAX_NAME) { "некорректное имя устройства" }

            return PairingPayload(
                port = port,
                pskBase64 = parts[2],
                displayName = name,
                version = version,
            )
        }
    }
}
