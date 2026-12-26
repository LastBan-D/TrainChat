package dev.trainchat.media

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.util.Base64
import androidx.exifinterface.media.ExifInterface
import androidx.test.core.app.ApplicationProvider
import java.io.File
import java.io.FileOutputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Branch coverage for bitmap guards, sampling, EXIF orientation and quality reduction. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ImageCompressorBranchCoverageTest {
    @get:Rule val folder = TemporaryFolder()
    private val context: Context get() = ApplicationProvider.getApplicationContext()

    private fun registerFile(name: String, bytes: ByteArray): Uri {
        val file = File(folder.root, name)
        FileOutputStream(file).use { it.write(bytes) }
        return Uri.fromFile(file)
    }

    private fun bitmapBytes(width: Int, height: Int, quality: Int = 95): ByteArray {
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        val pixels = IntArray(width * height) { index ->
            val x = index % width
            val y = index / width
            ((x * 37) and 0xFF) shl 16 or (((y * 53) and 0xFF) shl 8) or ((x + y) and 0xFF) or -0x1000000
        }
        bitmap.setPixels(pixels, 0, width, 0, 0, width, height)
        val out = java.io.ByteArrayOutputStream()
        bitmap.compress(Bitmap.CompressFormat.JPEG, quality, out)
        bitmap.recycle()
        return out.toByteArray()
    }

    private fun jpegWithSofDimensions(source: ByteArray, width: Int, height: Int): ByteArray {
        var offset = 2
        while (offset + 9 < source.size) {
            if (source[offset].toInt() and 0xFF != 0xFF) {
                offset++
            } else {
                val marker = source[offset + 1].toInt() and 0xFF
                if (marker == 0xC0 || marker == 0xC2) {
                    return source.copyOf().also {
                        val base = offset + 5
                        it[base] = (height ushr 8).toByte()
                        it[base + 1] = (height and 0xFF).toByte()
                        it[base + 2] = (width ushr 8).toByte()
                        it[base + 3] = (width and 0xFF).toByte()
                    }
                }
                if (marker in 0xD8..0xD9 || marker == 0x01 || marker in 0xD0..0xD7) {
                    offset += 2
                } else {
                    val length =
                        ((source[offset + 2].toInt() and 0xFF) shl 8) or (source[offset + 3].toInt() and 0xFF)
                    offset += 2 + length
                }
            }
        }
        error("SOF marker not found in fixture")
    }

    private fun jpegWithExifOrientation(source: ByteArray, orientation: Int): ByteArray {
        val exifHeader = byteArrayOf(0x45, 0x78, 0x69, 0x66, 0x00, 0x00)
        val tiff = byteArrayOf(
            'I'.code.toByte(), 'I'.code.toByte(),
            0x2A, 0x00,
            0x08, 0x00, 0x00, 0x00,
            0x01, 0x00,
            0x12, 0x01,
            0x03, 0x00,
            0x01, 0x00, 0x00, 0x00,
            orientation.toByte(), (orientation ushr 8).toByte(), 0, 0,
            0, 0, 0, 0,
        )
        val payload = exifHeader + tiff
        val app1 = byteArrayOf(
            0xFF.toByte(),
            0xE1.toByte(),
            ((payload.size + 2) ushr 8).toByte(),
            ((payload.size + 2) and 0xFF).toByte(),
        ) + payload
        return byteArrayOf(0xFF.toByte(), 0xD8.toByte()) + app1 + source.copyOfRange(2, source.size)
    }

    private fun decoded(encoded: String?): Bitmap {
        val bytes = Base64.decode(checkNotNull(encoded), Base64.NO_WRAP)
        return checkNotNull(BitmapFactory.decodeByteArray(bytes, 0, bytes.size))
    }

    @Test
    fun `missing input file is rejected`() {
        val invalid = Uri.fromFile(File(folder.root, "missing-image.bin"))
        assertNull(ImageCompressor.toBase64Jpeg(context, invalid))
    }

    @Test
    fun `image exceeding the side guard is rejected after bounds decode`() {
        val wide = registerFile("wide.jpg", jpegWithSofDimensions(bitmapBytes(16, 16), width = 20_001, height = 1))
        assertNull("side over 20000 px must be rejected", ImageCompressor.toBase64Jpeg(context, wide))
    }

    @Test
    fun `sampling reduces a large source through several powers of two`() {
        val uri = registerFile("large.jpg", bitmapBytes(400, 100))

        val result = decoded(ImageCompressor.toBase64Jpeg(context, uri, maxSide = 32, maxBytes = 180_000))
        assertTrue(maxOf(result.width, result.height) <= 32)
        assertTrue("sampling must keep a non-empty image", result.width > 0 && result.height > 0)
        result.recycle()
    }

    @Test
    fun `image within the side budget keeps its aspect without scaling`() {
        val uri = registerFile("small.jpg", bitmapBytes(48, 24))

        val result = decoded(ImageCompressor.toBase64Jpeg(context, uri, maxSide = 48, maxBytes = 180_000))
        assertEquals(48, result.width)
        assertEquals(24, result.height)
        result.recycle()
    }

    @Test
    fun `quality is reduced until the encoded jpeg fits the byte budget`() {
        val uri = registerFile("budget.jpg", bitmapBytes(96, 96))
        val unbudgeted = checkNotNull(
            ImageCompressor.toBase64Jpeg(context, uri, maxSide = 96, maxBytes = 180_000),
        )
        val sizeAt85 = Base64.decode(unbudgeted, Base64.NO_WRAP).size

        val encoded = ImageCompressor.toBase64Jpeg(context, uri, maxSide = 96, maxBytes = sizeAt85 - 1)
        assertNotNull("compression should succeed at a lower quality", encoded)
        val reducedSize = Base64.decode(encoded, Base64.NO_WRAP).size
        assertTrue("reduced quality must fit the smaller budget", reducedSize <= sizeAt85 - 1)
        assertTrue("quality reduction must produce a smaller jpeg", reducedSize < sizeAt85)
    }

    @Test
    fun `normal exif orientation keeps the original dimensions`() {
        val uri = registerFile(
            "normal.jpg",
            jpegWithExifOrientation(bitmapBytes(40, 20), ExifInterface.ORIENTATION_NORMAL),
        )

        val result = decoded(ImageCompressor.toBase64Jpeg(context, uri, maxSide = 1600))
        assertEquals(40, result.width)
        assertEquals(20, result.height)
        result.recycle()
    }

    @Test
    fun `oversized jpeg is resized when lower quality alone cannot meet budget`() {
        val uri = registerFile("resize.jpg", bitmapBytes(320, 320))
        val encoded = checkNotNull(ImageCompressor.toBase64Jpeg(context, uri, maxBytes = 2_000))
        assertTrue(Base64.decode(encoded, Base64.NO_WRAP).size <= 2_000)
        val result = decoded(encoded)
        assertTrue(result.width in 1 until 320)
        result.recycle()
    }

    @Test
    fun `quarter turns and diagonal flips swap width and height`() {
        val orientations = listOf(
            ExifInterface.ORIENTATION_ROTATE_90,
            ExifInterface.ORIENTATION_ROTATE_270,
            ExifInterface.ORIENTATION_TRANSPOSE,
            ExifInterface.ORIENTATION_TRANSVERSE,
        )
        for (orientation in orientations) {
            val uri = registerFile(
                "rotate-$orientation.jpg",
                jpegWithExifOrientation(bitmapBytes(40, 20), orientation),
            )

            val result = decoded(ImageCompressor.toBase64Jpeg(context, uri, maxSide = 1600))
            assertEquals(20, result.width)
            assertEquals(40, result.height)
            result.recycle()
        }
    }

    @Test
    fun `180 degree exif orientation preserves dimensions`() {
        val uri = registerFile(
            "rotate-180.jpg",
            jpegWithExifOrientation(bitmapBytes(40, 20), ExifInterface.ORIENTATION_ROTATE_180),
        )

        val result = decoded(ImageCompressor.toBase64Jpeg(context, uri, maxSide = 1600))
        assertEquals(40, result.width)
        assertEquals(20, result.height)
        result.recycle()
    }

    @Test
    fun `horizontal and vertical exif flips preserve dimensions`() {
        for (orientation in listOf(ExifInterface.ORIENTATION_FLIP_HORIZONTAL, ExifInterface.ORIENTATION_FLIP_VERTICAL)) {
            val uri = registerFile(
                "flip-$orientation.jpg",
                jpegWithExifOrientation(bitmapBytes(40, 20), orientation),
            )

            val result = decoded(ImageCompressor.toBase64Jpeg(context, uri, maxSide = 1600))
            assertEquals(40, result.width)
            assertEquals(20, result.height)
            result.recycle()
        }
    }
}
