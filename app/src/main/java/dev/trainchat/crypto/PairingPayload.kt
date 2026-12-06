package dev.trainchat.crypto

/**
 * Содержимое QR-кода, по которому гость подключается к хосту.
 *
 * Формат строки: `1|ИмяВBluetooth|UUID|PSK(base64)|ОтображаемоеИмя`.
 *
 * MAC-адрес в QR не кладём: с Android 6 приложения не видят настоящий MAC
 * (всегда `02:00:00:00:00:00`). Вместо этого хост на время спаривания
 * переименовывает адаптер в `TrainChat-XXXX`, гость находит его обычным
 * поиском и подключается по UUID сервиса.
 */
data class PairingPayload(
    val adapterName: String,
    val serviceUuid: String,
    val pskBase64: String,
    val displayName: String,
    val version: Int = 1,
) {

    fun psk(): ByteArray = java.util.Base64.getDecoder().decode(pskBase64)

    fun encode(): String = listOf(version, adapterName, serviceUuid, pskBase64, displayName)
        .joinToString(SEPARATOR)

    companion object {
        const val VERSION: Int = 1
        private const val SEPARATOR = "|"
        private const val PSK_SIZE = 32
        private const val MAX_NAME = 32

        val ADAPTER_NAME_PATTERN = Regex("^TrainChat-[A-Z0-9]{4}$")

        fun decode(text: String): PairingPayload {
            val parts = text.trim().split(SEPARATOR)
            require(parts.size == 5) { "ожидалось 5 полей, получено ${parts.size}" }

            val version = parts[0].toIntOrNull()
                ?: throw IllegalArgumentException("некорректная версия")
            require(version == VERSION) { "неподдерживаемая версия QR: $version" }

            val adapterName = parts[1]
            require(ADAPTER_NAME_PATTERN.matches(adapterName)) {
                "некорректное имя адаптера"
            }

            val uuid = parts[2]
            require(runCatching { java.util.UUID.fromString(uuid) }.isSuccess) {
                "некорректный UUID сервиса"
            }

            val pskBytes = runCatching { java.util.Base64.getDecoder().decode(parts[3]) }
                .getOrElse { throw IllegalArgumentException("PSK не декодируется") }
            require(pskBytes.size == PSK_SIZE) { "PSK должен быть $PSK_SIZE байт" }

            val name = parts[4]
            require(name.isNotBlank() && name.length <= MAX_NAME) { "некорректное имя устройства" }

            return PairingPayload(
                adapterName = adapterName,
                serviceUuid = uuid,
                pskBase64 = parts[3],
                displayName = name,
                version = version,
            )
        }
    }
}
