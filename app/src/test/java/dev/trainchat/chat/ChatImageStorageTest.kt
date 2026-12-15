package dev.trainchat.chat

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.Base64
import java.io.ByteArrayOutputStream
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ChatImageStorageTest {

    @Test
    fun `valid bounded jpeg passes format and decode checks`() {
        val bitmap = Bitmap.createBitmap(64, 32, Bitmap.Config.ARGB_8888)
        try {
            val bytes = ByteArrayOutputStream().use { output ->
                assertTrue(bitmap.compress(Bitmap.CompressFormat.JPEG, 85, output))
                output.toByteArray()
            }
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
            val encoded = Base64.encodeToString(bytes, Base64.NO_WRAP)

            assertTrue(
                "bytes=${bytes.size} mime=${bounds.outMimeType} bounds=${bounds.outWidth}x${bounds.outHeight}",
                isSafeChatImage(encoded),
            )
        } finally {
            bitmap.recycle()
        }
    }

    @Test
    fun `malformed and oversized images are rejected`() {
        assertFalse(isSafeChatImage("not-base64"))
        assertFalse(isSafeChatImage("A".repeat(ChatRepository.MAX_IMAGE_BASE64 + 4)))
        assertFalse(isSafeChatImageBounds("image/gif", 10, 10))
        assertFalse(isSafeChatImageBounds("image/png", 10_001, 10_001))
        assertFalse(isSafeChatImageBounds("image/jpeg", 10_000, 4_001))
        assertTrue(isSafeChatImageBounds("image/webp", 2_000, 2_000))
    }
}
