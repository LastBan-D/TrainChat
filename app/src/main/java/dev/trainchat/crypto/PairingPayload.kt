package dev.trainchat.crypto

import java.nio.charset.StandardCharsets
import java.util.Base64

/**
 * Содержимое QR-кода для подключения по локальной сети.
 *
 * v4: `4|Порт|PSK(base64)|Имя(base64url)|SSID(base64url)|Пароль(base64url)|Адрес(base64url)`
 *
 * SSID/пароль нужны для автоматического подключения к LocalOnlyHotspot.
 * Поля кодируются base64url, чтобы `|` в имени/SSID не ломал формат.
 * v3 (старый формат `3|Порт|PSK|Имя`) продолжает читаться.
 */
data class PairingPayload(
    val port: Int,
    val pskBase64: String,
    val displayName: String,
    val wifiSsid: String? = null,
    val wifiPassword: String? = null,
    val hostAddress: String? = null,
    val version: Int = VERSION,
) {

    fun psk(): ByteArray = Base64.getDecoder().decode(pskBase64)

    /** Первые 4 байта ключа — для сверки «глазами», что QR прочитан верно. */
    fun fingerprint(): String = psk().copyOf(4).joinToString("") { "%02x".format(it) }

    val hasWifi: Boolean
        get() = !wifiSsid.isNullOrBlank() && !wifiPassword.isNullOrBlank()

    fun encode(): String = listOf(
        VERSION,
        port,
        pskBase64,
        encodeText(displayName),
        encodeText(wifiSsid.orEmpty()),
        encodeText(wifiPassword.orEmpty()),
        encodeText(hostAddress.orEmpty()),
    ).joinToString(SEPARATOR)

    companion object {
        const val VERSION: Int = 4
        private const val LEGACY_VERSION: Int = 3
        private const val SEPARATOR = "|"
        private const val PSK_SIZE = 32
        private const val MAX_NAME = 32
        private const val MAX_SSID_BYTES = 32
        private const val MIN_PASSPHRASE = 8
        private const val MAX_PASSPHRASE = 63
        private const val MAX_ADDRESS = 64
        const val DEFAULT_PORT: Int = 8988

        fun decode(text: String): PairingPayload {
            val parts = text.trim().split(SEPARATOR)
            val version = parts.firstOrNull()?.toIntOrNull()
                ?: throw IllegalArgumentException("некорректная версия")

            return when (version) {
                LEGACY_VERSION -> decodeLegacy(parts)
                VERSION -> decodeV4(parts)
                else -> throw IllegalArgumentException("неподдерживаемая версия QR: $version")
            }
        }

        private fun decodeLegacy(parts: List<String>): PairingPayload {
            require(parts.size == 4) { "ожидалось 4 поля, получено ${parts.size}" }

            val port = parts[1].toIntOrNull()
                ?: throw IllegalArgumentException("некорректный порт")
            require(port in 1024..65535) { "недопустимый порт: $port" }

            val pskBytes = decodePsk(parts[2])
            require(pskBytes.size == PSK_SIZE) { "PSK должен быть $PSK_SIZE байт" }

            val name = parts[3]
            require(name.isNotBlank() && name.length <= MAX_NAME) { "некорректное имя устройства" }

            return PairingPayload(
                port = port,
                pskBase64 = parts[2],
                displayName = name,
                version = LEGACY_VERSION,
            )
        }

        private fun decodeV4(parts: List<String>): PairingPayload {
            require(parts.size == 7) { "ожидалось 7 полей, получено ${parts.size}" }

            val port = parts[1].toIntOrNull()
                ?: throw IllegalArgumentException("некорректный порт")
            require(port in 1024..65535) { "недопустимый порт: $port" }

            val pskBytes = decodePsk(parts[2])
            require(pskBytes.size == PSK_SIZE) { "PSK должен быть $PSK_SIZE байт" }

            val name = decodeText(parts[3])
            require(name.isNotBlank() && name.length <= MAX_NAME) { "некорректное имя устройства" }

            val ssid = decodeText(parts[4]).ifBlank { null }
            ssid?.let {
                require(it.toByteArray(StandardCharsets.UTF_8).size <= MAX_SSID_BYTES) {
                    "SSID слишком длинный"
                }
            }

            val password = decodeText(parts[5]).ifBlank { null }
            password?.let {
                require(it.length in MIN_PASSPHRASE..MAX_PASSPHRASE) {
                    "некорректная длина пароля Wi-Fi"
                }
                require(it.all { char -> char.code in 0x20..0x7E }) {
                    "пароль Wi-Fi должен быть ASCII"
                }
            }
            require((ssid == null) == (password == null)) {
                "SSID и пароль должны быть либо оба, либо ни одного"
            }

            val address = decodeText(parts[6]).ifBlank { null }
            address?.let { require(it.length <= MAX_ADDRESS) { "слишком длинный адрес" } }

            return PairingPayload(
                port = port,
                pskBase64 = parts[2],
                displayName = name,
                wifiSsid = ssid,
                wifiPassword = password,
                hostAddress = address,
                version = VERSION,
            )
        }

        private fun decodePsk(encoded: String): ByteArray =
            runCatching { Base64.getDecoder().decode(encoded) }
                .getOrElse { throw IllegalArgumentException("PSK не декодируется") }

        private fun encodeText(value: String): String =
            Base64.getUrlEncoder().withoutPadding()
                .encodeToString(value.toByteArray(StandardCharsets.UTF_8))

        private fun decodeText(value: String): String = runCatching {
            String(Base64.getUrlDecoder().decode(value), StandardCharsets.UTF_8)
        }.getOrElse { throw IllegalArgumentException("поле QR не декодируется") }
    }
}
