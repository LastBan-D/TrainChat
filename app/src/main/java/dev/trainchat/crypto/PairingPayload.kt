package dev.trainchat.crypto

/**
 * Содержимое QR-кода, по которому гость подключается к хосту.
 *
 * Формат строки: `1|MAC|UUID|PSK(base64)|Имя`.
 * PSK — 32 случайных байта, сгенерированных хостом. Он передаётся только
 * «глаза в глаза» через QR и больше нигде не публикуется: без него подключиться
 * к каналу невозможно.
 */
data class PairingPayload(
    val hostMac: String,
    val serviceUuid: String,
    val pskBase64: String,
    val hostName: String,
    val version: Int = 1,
) {

    fun psk(): ByteArray = java.util.Base64.getDecoder().decode(pskBase64)

    fun encode(): String = listOf(version, hostMac, serviceUuid, pskBase64, hostName)
        .joinToString(SEPARATOR)

    companion object {
        const val VERSION: Int = 1
        private const val SEPARATOR = "|"
        private const val PSK_SIZE = 32
        private const val MAX_NAME = 32
        private val MAC_PATTERN = Regex("^([0-9A-Fa-f]{2}:){5}[0-9A-Fa-f]{2}$")

        fun decode(text: String): PairingPayload {
            val parts = text.split(SEPARATOR)
            require(parts.size == 5) { "ожидалось 5 полей, получено ${parts.size}" }

            val version = parts[0].toIntOrNull()
                ?: throw IllegalArgumentException("некорректная версия")
            require(version == VERSION) { "неподдерживаемая версия QR: $version" }

            val mac = parts[1]
            require(MAC_PATTERN.matches(mac)) { "некорректный MAC-адрес" }

            val uuid = parts[2]
            require(runCatching { java.util.UUID.fromString(uuid) }.isSuccess) {
                "некорректный UUID сервиса"
            }

            val psk = parts[3]
            val pskBytes = runCatching { java.util.Base64.getDecoder().decode(psk) }
                .getOrElse { throw IllegalArgumentException("PSK не декодируется") }
            require(pskBytes.size == PSK_SIZE) { "PSK должен быть $PSK_SIZE байт" }

            val name = parts[4]
            require(name.isNotBlank() && name.length <= MAX_NAME) { "некорректное имя устройства" }

            return PairingPayload(
                hostMac = mac.uppercase(),
                serviceUuid = uuid,
                pskBase64 = psk,
                hostName = name,
                version = version,
            )
        }
    }
}
