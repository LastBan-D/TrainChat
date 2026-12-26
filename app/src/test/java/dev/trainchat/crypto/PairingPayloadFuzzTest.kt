package dev.trainchat.crypto

import kotlin.random.Random
import org.junit.Assert.fail
import org.junit.Test

/**
 * Фаззинг QR-данных: любая случайная строка должна давать
 * IllegalArgumentException, а не падение приложения.
 */
class PairingPayloadFuzzTest {

    @Test
    fun `random strings never crash decoder`() {
        val random = Random(20261226)
        repeat(5_000) {
            val length = random.nextInt(160)
            val builder = StringBuilder(length)
            repeat(length) {
                builder.append(random.nextInt(0x20, 0x7F).toChar())
            }
            try {
                PairingPayload.decode(builder.toString())
                fail("accepted malformed pairing data at sample $it")
            } catch (_: IllegalArgumentException) {
                // ожидаемо: некорректные данные
            } catch (error: Throwable) {
                fail("неожиданное исключение: $error для строки «$builder»")
            }
        }
    }
}
