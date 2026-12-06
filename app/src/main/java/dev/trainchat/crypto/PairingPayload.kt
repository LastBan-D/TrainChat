package dev.trainchat.crypto

/**
 * Содержимое QR-кода для подключения по Wi-Fi.
 *
 * Формат: `2|SSID|Пароль|Порт|PSK(base64)|Имя`.
 *
 * Хост поднимает локальную точку доступа (`LocalOnlyHotspot`) без интернета,
 * гость подключается к ней, находит шлюз (это и есть хост) и открывает TCP.
 */
data class PairingPayload(
    val ssid: String,
    val passphrase: String,
    val port: Int,
    val pskBase64: String,
    val displayName: String,
    val version: Int = 2,
) {

    fun psk(): ByteArray = java.util.Base64.getDecoder().decode(pskBase64)

    fun encode(): String =
        listOf(version, ssid, passphrase, port, pskBase64, displayName).joinToString(SEPARATOR)

    companion object {
        const val VERSION: Int = 2
        private const val SEPARATOR = "|"
        private const val PSK_SIZE = 32
        private const val MAX_NAME = 32
        const val DEFAULT_PORT: Int = 8988

        fun decode(text: String): PairingPayload {
            val parts = text.trim().split(SEPARATOR)
            require(parts.size == 6) { "ожидалось 6 полей, получено ${parts.size}" }

            val version = parts[0].toIntOrNull()
                ?: throw IllegalArgumentException("некорректная версия")
            require(version == VERSION) { "неподдерживаемая версия QR: $version" }

            val ssid = parts[1]
            require(ssid.isNotBlank() && ssid.length <= 32) { "некорректное имя сети" }

            val passphrase = parts[2]
            require(passphrase.length in 8..63) { "некорректный пароль сети" }

            val port = parts[3].toIntOrNull()
                ?: throw IllegalArgumentException("некорректный порт")
            require(port in 1024..65535) { "недопустимый порт: $port" }

            val pskBytes = runCatching { java.util.Base64.getDecoder().decode(parts[4]) }
                .getOrElse { throw IllegalArgumentException("PSK не декодируется") }
            require(pskBytes.size == PSK_SIZE) { "PSK должен быть $PSK_SIZE байт" }

            val name = parts[5]
            require(name.isNotBlank() && name.length <= MAX_NAME) { "некорректное имя устройства" }

            return PairingPayload(
                ssid = ssid,
                passphrase = passphrase,
                port = port,
                pskBase64 = parts[4],
                displayName = name,
                version = version,
            )
        }
    }
}
