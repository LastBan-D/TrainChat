package dev.trainchat.media

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.util.Base64
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ImageCompressorTest {
    @get:Rule val folder = TemporaryFolder()

    @Test
    fun `compresses photo to bounded jpeg that can be decoded`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val bitmap = Bitmap.createBitmap(320, 160, Bitmap.Config.ARGB_8888)
        val source = folder.newFile("photo.jpg")
        source.outputStream().use { bitmap.compress(Bitmap.CompressFormat.JPEG, 95, it) }
        bitmap.recycle()

        val encoded = ImageCompressor.toBase64Jpeg(context, Uri.fromFile(source), maxSide = 96, maxBytes = 30_000)

        assertNotNull(encoded)
        val bytes = Base64.decode(encoded, Base64.NO_WRAP)
        assertTrue(bytes.size <= 30_000)
        val decoded = BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
        assertNotNull(decoded)
        assertTrue(maxOf(decoded.width, decoded.height) <= 96)
        decoded.recycle()
    }

    @Test
    fun `invalid and oversized output budget are rejected`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val invalid = Uri.fromFile(folder.root.resolve("missing-image.bin"))
        val bitmap = Bitmap.createBitmap(64, 64, Bitmap.Config.ARGB_8888)
        val source = folder.newFile("photo.jpg")
        source.outputStream().use { bitmap.compress(Bitmap.CompressFormat.JPEG, 90, it) }
        bitmap.recycle()

        assertNull(ImageCompressor.toBase64Jpeg(context, invalid))
        assertNull(ImageCompressor.toBase64Jpeg(context, Uri.fromFile(source), maxSide = 64, maxBytes = 1))
    }
}
