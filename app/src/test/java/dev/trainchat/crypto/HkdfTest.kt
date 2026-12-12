package dev.trainchat.crypto

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test

/** Официальные тест-векторы RFC 5869, приложение A. */
class HkdfTest {

    private fun hex(value: String): ByteArray = value.chunked(2).map { it.toInt(16).toByte() }.toByteArray()

    @Test
    fun `rfc 5869 test case 1`() {
        val ikm = hex("0b".repeat(22))
        val salt = hex("000102030405060708090a0b0c")
        val info = hex("f0f1f2f3f4f5f6f7f8f9")

        val prk = Hkdf.extract(salt, ikm)
        val okm = Hkdf.expand(prk, info, 42)

        assertArrayEquals(
            hex("077709362c2e32df0ddc3f0dc47bba6390b6c73bb50f9c3122ec844ad7c2b3e5"),
            prk,
        )
        assertArrayEquals(
            hex(
                "3cb25f25faacd57a90434f64d0362f2a2d2d0a90cf1a5a4c5db02d56ecc4c5bf" +
                    "34007208d5b887185865",
            ),
            okm,
        )
    }

    @Test
    fun `rfc 5869 test case 3 - empty salt and info`() {
        val ikm = hex("0b".repeat(22))

        val prk = Hkdf.extract(ByteArray(0), ikm)
        val okm = Hkdf.expand(prk, ByteArray(0), 42)

        assertArrayEquals(
            hex("19ef24a32c717b167f33a91d6f648bdf96596776afdb6377ac434c1c293ccb04"),
            prk,
        )
        assertArrayEquals(
            hex(
                "8da4e775a563c18f715f802a063c5a31b8a11f5c5ee1879ec3454e5f3c738d2d" +
                    "9d201395faa4b61a96c8",
            ),
            okm,
        )
    }

    @Test
    fun `long output is deterministic`() {
        val prk = Hkdf.extract(ByteArray(32) { 7 }, ByteArray(32) { 9 })

        val first = Hkdf.expand(prk, "info".toByteArray(), 100)
        val second = Hkdf.expand(prk, "info".toByteArray(), 100)

        assertEquals(100, first.size)
        assertArrayEquals(first, second)
    }
}
