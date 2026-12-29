package dev.trainchat.chat

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.Base64
import java.io.ByteArrayOutputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Covers base64, MIME, dimension and UTF-8 byte splitting guards in [ChatImageStorageKt]. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class ChatImageStorageCoverageTest {

    private fun encodedBitmap(format: Bitmap.CompressFormat): String {
        val bitmap = Bitmap.createBitmap(16, 16, Bitmap.Config.ARGB_8888)
        try {
            val bytes = ByteArrayOutputStream().use { output ->
                assertTrue(bitmap.compress(format, 90, output))
                output.toByteArray()
            }
            return Base64.encodeToString(bytes, Base64.NO_WRAP)
        } finally {
            bitmap.recycle()
        }
    }

    @Test
    fun `isSafeChatImage rejects blank oversized unpadded and non-base64 input`() {
        assertFalse(isSafeChatImage(" "))
        assertFalse(isSafeChatImage("A".repeat(ChatRepository.MAX_IMAGE_BASE64 + 4)))
        assertFalse(isSafeChatImage("AAA"))
        assertFalse(isSafeChatImage("AA-A"))

        val allBase64Chars = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/=AAA"
        assertEquals(0, allBase64Chars.length % 4)
        assertFalse(isSafeChatImage(allBase64Chars))

        val withInvalidChar = allBase64Chars + "-AAA"
        assertEquals(0, withInvalidChar.length % 4)
        assertFalse(isSafeChatImage(withInvalidChar))
    }

    @Test
    fun `isSafeChatImage rejects base64-encoded payloads larger than the image budget`() {
        val oversized = Base64.encodeToString(ByteArray(MAX_CHAT_IMAGE_BYTES + 1), Base64.NO_WRAP)
        assertFalse(isSafeChatImage(oversized))
    }

    @Test
    fun `isSafeChatImage accepts bounded jpeg and png bitmaps`() {
        assertTrue(isSafeChatImage(encodedBitmap(Bitmap.CompressFormat.JPEG)))
        assertTrue(isSafeChatImage(encodedBitmap(Bitmap.CompressFormat.PNG)))
    }

    @Test
    fun `isSafeChatImageBounds enforces mime side and pixel limits`() {
        assertTrue(isSafeChatImageBounds("image/jpeg", 1, 1))
        assertTrue(isSafeChatImageBounds("image/png", 4_000, 2_000))
        assertTrue(isSafeChatImageBounds("image/webp", 1_900, 4_096))
        assertFalse(isSafeChatImageBounds(null, 10, 10))
        assertFalse(isSafeChatImageBounds("image/gif", 10, 10))
        assertFalse(isSafeChatImageBounds("image/png", 0, 10))
        assertFalse(isSafeChatImageBounds("image/png", 4_097, 10))
        assertFalse(isSafeChatImageBounds("image/png", 10, 0))
        assertFalse(isSafeChatImageBounds("image/png", 10, 4_097))
        assertFalse(isSafeChatImageBounds("image/png", 4_000, 2_001))
    }

    @Test
    fun `splitByUtf8Bytes splits by code point byte width without exceeding the budget`() {
        assertTrue(splitByUtf8Bytes("", 8).isEmpty())

        val mixed = "aФ中😀b"
        val parts = splitByUtf8Bytes(mixed, 4)
        assertEquals(listOf("aФ", "中", "😀", "b"), parts)
        assertEquals(mixed, parts.joinToString(""))
        assertTrue(parts.all { it.toByteArray().size <= 4 })

        assertEquals(listOf("Ф", "中", "😀"), splitByUtf8Bytes("Ф中😀", 3))
        assertEquals(listOf("😀"), splitByUtf8Bytes("😀", 4))
        assertTrue("a lone code point wider than the budget is kept whole", splitByUtf8Bytes("😀", 1) == listOf("😀"))
    }

    @Test
    fun `detectImageMime identifies supported signatures without decoding image content`() {
        val png = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A)
        val jpeg = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte())
        val webp = byteArrayOf(0x52, 0x49, 0x46, 0x46, 0, 0, 0, 0, 0x57, 0x45, 0x42, 0x50)
        val unknown = byteArrayOf(0, 1, 2, 3)
        val shortJpeg = byteArrayOf(0xFF.toByte(), 0xD8.toByte())
        val riffWithoutWebp = byteArrayOf(0x52, 0x49, 0x46, 0x46, 0, 0, 0, 0, 0x41, 0x56, 0x49, 0x46)
        val webpWithoutRiff = byteArrayOf(0x52, 0x49, 0x46, 0x58, 0, 0, 0, 0, 0x57, 0x45, 0x42, 0x50)

        val results = listOf(png, jpeg, webp, unknown, shortJpeg, riffWithoutWebp, webpWithoutRiff, ByteArray(0))
            .map(::detectImageMime)
        assertEquals(
            listOf("image/png", "image/jpeg", "image/webp", null, null, null, null, null),
            results,
        )
        assertFalse(isSafeChatImageBounds("image/png", 0, 8))
        assertFalse(isSafeChatImageBounds("image/png", 8, 0))
        assertFalse(isSafeChatImageBounds("image/png", 4_096, 4_096))
        assertFalse(isSafeChatImageBounds("image/gif", 8, 8))
        assertTrue(isSafeChatImageBounds("image/webp", 4_096, 1))
    }

    @Test
    fun `bitmap decode bounds helper accepts only known mime types and valid dimensions`() {
        val bytes = ByteArrayOutputStream().use { output ->
            val bitmap = Bitmap.createBitmap(8, 8, Bitmap.Config.ARGB_8888)
            try {
                assertTrue(bitmap.compress(Bitmap.CompressFormat.PNG, 100, output))
            } finally {
                bitmap.recycle()
            }
            output.toByteArray()
        }
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)

        assertTrue(isSafeChatImageBounds("image/png", bounds.outWidth, bounds.outHeight))
        assertEquals(
            bounds.outMimeType in setOf("image/jpeg", "image/png", "image/webp"),
            isSafeChatImageBounds(bounds.outMimeType, bounds.outWidth, bounds.outHeight),
        )
    }
}
