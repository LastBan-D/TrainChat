package dev.trainchat.crypto

import java.nio.charset.StandardCharsets
import java.util.Base64

/**
 * Содержимое QR-кода для подключения по Bluetooth LE.
 *
 * v5: `5|Порт|PSK(base64)|Имя(base64url)|SSID(base64url)|Пароль(base64url)|Адрес(base64url)|КлючХоста(base64url)`
 *
 * Порт, SSID, пароль и адрес сохранены для чтения старой истории. BLE их не использует.
 * Поля кодируются base64url, чтобы `|` в имени/SSID не ломал формат.
 * Ключ хоста в v5 пиннит подпись Hello и не даёт подменить хоста при
 * известном PSK. v4 (без ключа) и v3 читаются для совместимости.
 */
data class PairingPayload(
    val port: Int,
    val pskBase64: String,
    val displayName: String,
    val wifiSsid: String? = null,
    val wifiPassword: String? = null,
    val hostAddress: String? = null,
    /** Публичный ключ подписи хоста (X.509 DER, base64) из QR v5. */
    val hostSigningKey: String? = null,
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
        encodeText(hostSigningKey.orEmpty()),
    ).joinToString(SEPARATOR)

    companion object {
        const val VERSION: Int = 5
        const val MAX_ENCODED_CHARS = 4_096
        private const val LEGACY_VERSION: Int = 3
        private const val VERSION_V4: Int = 4
        private const val SEPARATOR = "|"
        private const val PSK_SIZE = 32
        private const val MAX_NAME = 32
        private const val MAX_SSID_BYTES = 32
        private const val MIN_PASSPHRASE = 8
        private const val MAX_PASSPHRASE = 63
        private const val MAX_ADDRESS = 64
        const val DEFAULT_PORT: Int = 8988

        /** Октет IPv4: 0–255, без ведущих нулей. */
        private const val IPV4_OCTET = "(25[0-5]|2[0-4][0-9]|1[0-9]{2}|[1-9]?[0-9])"

        /** Ровно четыре октета через точку: 192.168.43.1, но не 999.1.1.1 и не 1.2.3. */
        private val IPV4_REGEX = Regex("""^${IPV4_OCTET}(\.${IPV4_OCTET}){3}$""")

        /**
         * Структура IPv6: группы hex, сжатие `::` и IPv4-хвосты
         * (включая `::ffff:192.168.1.1`). Символьный набор ограничен
         * `[0-9A-Fa-f:.]`, поэтому «example.com» сюда не попадает.
         */
        private val IPV6_REGEX = Regex(
            """(([0-9A-Fa-f]{1,4}:){7}[0-9A-Fa-f]{1,4}|""" +
                """([0-9A-Fa-f]{1,4}:){1,7}:|""" +
                """([0-9A-Fa-f]{1,4}:){1,6}:[0-9A-Fa-f]{1,4}|""" +
                """([0-9A-Fa-f]{1,4}:){1,5}(:[0-9A-Fa-f]{1,4}){1,2}|""" +
                """([0-9A-Fa-f]{1,4}:){1,4}(:[0-9A-Fa-f]{1,4}){1,3}|""" +
                """([0-9A-Fa-f]{1,4}:){1,3}(:[0-9A-Fa-f]{1,4}){1,4}|""" +
                """([0-9A-Fa-f]{1,4}:){1,2}(:[0-9A-Fa-f]{1,4}){1,5}|""" +
                """[0-9A-Fa-f]{1,4}:((:[0-9A-Fa-f]{1,4}){1,6})|""" +
                """:((:[0-9A-Fa-f]{1,4}){1,7}|:)|""" +
                """([0-9A-Fa-f]{1,4}:){6}${IPV4_OCTET}(\.${IPV4_OCTET}){3}|""" +
                """::(ffff(:0{1,4}){0,1}:)?([0-9A-Fa-f]{1,4}:){0,4}""" +
                """${IPV4_OCTET}(\.${IPV4_OCTET}){3}|""" +
                """([0-9A-Fa-f]{1,4}:){1,4}:${IPV4_OCTET}(\.${IPV4_OCTET}){3})""",
        )

        /** Имя из mDNS/DNS в ручном вводе: метки букв/цифр/дефиса через точку. */
        private val HOSTNAME_REGEX = Regex(
            """^[A-Za-z0-9]([A-Za-z0-9-]{0,61}[A-Za-z0-9])?(\.[A-Za-z0-9]([A-Za-z0-9-]{0,61}[A-Za-z0-9])?)*$""",
        )

        fun decode(text: String): PairingPayload {
            require(text.length <= MAX_ENCODED_CHARS) { "слишком длинный код комнаты" }
            val parts = text.trim().split(SEPARATOR)
            val version = parts.firstOrNull()?.toIntOrNull()
                ?: throw IllegalArgumentException("некорректная версия")

            return when (version) {
                LEGACY_VERSION -> decodeLegacy(parts)
                VERSION_V4 -> decodeV4(parts, version = VERSION_V4)
                VERSION -> decodeV5(parts)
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

        private fun decodeV5(parts: List<String>): PairingPayload {
            require(parts.size == 8) { "ожидалось 8 полей, получено ${parts.size}" }
            val base = decodeV4(parts.take(7), version = VERSION)
            val hostKey = decodeText(parts[7]).ifBlank { null }
            hostKey?.let {
                require(DeviceIdentityVerifier.isValidPublicKey(it)) {
                    "некорректный ключ подписи хоста"
                }
            }
            return base.copy(hostSigningKey = hostKey)
        }

        private fun decodeV4(parts: List<String>, version: Int): PairingPayload {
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

            val address = decodeText(parts[6]).trim().ifBlank { null }
            address?.let {
                require(it.length <= MAX_ADDRESS) { "слишком длинный адрес" }
                require(isValidHostAddress(it)) { "некорректный адрес хоста: $it" }
            }

            return PairingPayload(
                port = port,
                pskBase64 = parts[2],
                displayName = name,
                wifiSsid = ssid,
                wifiPassword = password,
                hostAddress = address,
                version = version,
            )
        }

        private fun decodePsk(encoded: String): ByteArray = runCatching { Base64.getDecoder().decode(encoded) }
            .getOrElse { throw IllegalArgumentException("PSK не декодируется") }

        private fun encodeText(value: String): String = Base64.getUrlEncoder().withoutPadding()
            .encodeToString(value.toByteArray(StandardCharsets.UTF_8))

        private fun decodeText(value: String): String = runCatching {
            String(Base64.getUrlDecoder().decode(value), StandardCharsets.UTF_8)
        }.getOrElse { throw IllegalArgumentException("поле QR не декодируется") }

        /**
         * Адрес хоста из QR или ручного ввода: только IPv4/IPv6-литерал.
         * Доменные имена не пропускаем — локальная сеть работает по IP,
         * а DNS-резолв внутри цикла ретраев давал бы исключения.
         *
         * Пустой адрес легален: без него гость ищет хост по UDP
         * (автоопределение), поэтому пустую строку не отвергаем.
         */
        fun isValidHostAddress(address: String): Boolean {
            val candidate = address.trim()
            if (candidate.isEmpty()) return true
            if (IPV4_REGEX.matches(candidate)) return true
            // IPv6 обязан содержать двоеточие; всё остальное — только
            // допустимые символы, их и проверяет структурный regex.
            // hex-группы регистронезависимы, IPv4-хвост тоже допускается.
            return candidate.contains(':') && IPV6_REGEX.matches(candidate)
        }

        /**
         * Ручной ввод: IP-литерал или hostname (`raspberrypi.local`).
         * QR строже — там всегда IP, домены из QR не приходят.
         */
        fun isValidManualHost(address: String): Boolean {
            val candidate = address.trim()
            if (isValidHostAddress(candidate)) return true
            // Числа и точки — уже не hostname: это почти наверняка битый IP.
            return candidate.length <= MAX_ADDRESS &&
                candidate.any { it.isLetter() } &&
                HOSTNAME_REGEX.matches(candidate)
        }
    }
}
