package dev.trainchat.proto

import org.junit.Assert.fail
import org.junit.Test
import java.security.SecureRandom
import kotlinx.serialization.SerializationException

/** Любые байты на входе декодера не должны ронять процесс. */
class MessageCodecFuzzTest {

    @Test
    fun `random bytes never crash decoder`() {
        val random = SecureRandom()
        repeat(5_000) {
            val bytes = ByteArray(random.nextInt(96))
            random.nextBytes(bytes)

            try {
                MessageCodec.decode(bytes)
            } catch (_: SerializationException) {
                // ожидаемо
            } catch (_: IllegalArgumentException) {
                // ожидаемо
            } catch (error: Throwable) {
                fail("неожиданное исключение: $error")
            }
        }
    }
}
