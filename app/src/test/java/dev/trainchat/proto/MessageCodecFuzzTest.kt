package dev.trainchat.proto

import kotlin.random.Random
import kotlinx.serialization.SerializationException
import org.junit.Assert.assertEquals
import org.junit.Assert.fail
import org.junit.Test

/** Любые байты на входе декодера не должны ронять процесс. */
class MessageCodecFuzzTest {

    @Test
    fun `random bytes never crash decoder`() {
        val random = Random(20261226)
        repeat(5_000) {
            val bytes = ByteArray(random.nextInt(96))
            random.nextBytes(bytes)

            try {
                val message = MessageCodec.decode(bytes)
                assertEquals(message, MessageCodec.decode(MessageCodec.encode(message)))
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
