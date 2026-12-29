package dev.trainchat.media

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.content.pm.ProviderInfo
import android.database.Cursor
import android.database.MatrixCursor
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.OpenableColumns
import android.util.Base64
import androidx.test.core.app.ApplicationProvider
import dev.trainchat.data.InstallTokenCipher
import dev.trainchat.data.SettingsStore
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileNotFoundException
import javax.crypto.spec.SecretKeySpec
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowContentResolver

/** Branch coverage for media probing, image compression guards and settings edge cases. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class AndroidMiscBranchCoverageTest {
    @get:Rule
    val folder = TemporaryFolder()

    private val context: Context get() = ApplicationProvider.getApplicationContext()
    private val prefs get() = context.getSharedPreferences("trainchat", Context.MODE_PRIVATE)

    @Before
    fun setUp() {
        resetSettingsSingleton()
        InstallTokenCipher.setKeySourceForTesting {
            SecretKeySpec(ByteArray(32) { it.toByte() }, "AES")
        }
        SettingsStore.init(context)
        prefs.edit().clear().commit()
    }

    @After
    fun tearDown() {
        prefs.edit().clear().commit()
        InstallTokenCipher.setKeySourceForTesting(null)
        resetSettingsSingleton()
    }

    @Suppress("UNCHECKED_CAST")
    private fun resetSettingsSingleton() {
        val prefsField = SettingsStore::class.java.getDeclaredField("prefs")
        prefsField.isAccessible = true
        prefsField.set(SettingsStore, null)
        val cacheField = SettingsStore::class.java.getDeclaredField("hostScopedTokens")
        cacheField.isAccessible = true
        (cacheField.get(SettingsStore) as MutableMap<String, String>).clear()
    }

    private fun resumeKeyForTests(uri: String, revision: String? = null): String {
        val material = buildString {
            append(uri)
            if (!revision.isNullOrBlank()) {
                append('\n')
                append(revision)
            }
        }
        val digest = java.security.MessageDigest.getInstance("SHA-256")
            .digest(material.toByteArray(Charsets.UTF_8))
        return "resume_" + digest.joinToString("") { "%02x".format(it.toInt() and 0xFF) }
    }

    @Test
    fun `resume positions clamp negative exact and legacy values to zero`() {
        val uri = "content://videos/negative-exact"
        val exactKey = resumeKeyForTests(uri, "rev")
        prefs.edit().putLong(exactKey, -500L).commit()
        assertEquals(0L, SettingsStore.resumePosition(uri, "rev"))

        val legacyUri = "content://videos/negative-legacy"
        val legacyKey = resumeKeyForTests(legacyUri)
        prefs.edit().putLong(legacyKey, -700L).commit()
        assertEquals(0L, SettingsStore.resumePosition(legacyUri, "rev-2"))
        assertFalse(prefs.contains(legacyKey))
        assertEquals(0L, prefs.getLong(resumeKeyForTests(legacyUri, "rev-2"), -1L))
    }

    @Test
    fun `host pins migrate blank legacy aliases and write canonical keys`() {
        val fullId = "12345678" + "e".repeat(56)
        val legacyKey = "host_pin_12345678"
        prefs.edit().putString(legacyKey, "   ").commit()
        assertNull(SettingsStore.pinnedHostKey(fullId))

        assertTrue(SettingsStore.pinHostKeyIfAbsent(fullId, "pin-1"))
        assertEquals("pin-1", prefs.getString("host_pin_$fullId", null))
        assertFalse(prefs.contains(legacyKey))
        assertEquals("pin-1", SettingsStore.pinnedHostKey(fullId))

        val secondId = "87654321" + "f".repeat(56)
        assertTrue(SettingsStore.pinHostKeyIfAbsent(secondId, "pin-2"))
        assertEquals("pin-2", prefs.getString("host_pin_$secondId", null))
    }

    private fun registerProvider(authority: String, provider: ContentProvider) {
        provider.attachInfo(context, ProviderInfo().apply { this.authority = authority })
        ShadowContentResolver.registerProviderInternal(authority, provider)
    }

    private class ProbeProvider(
        private val columns: Array<String>,
        private val rows: List<Array<Any?>>,
        private val openFileResult: (() -> ParcelFileDescriptor?)? = null,
    ) : ContentProvider() {
        override fun onCreate() = true

        override fun query(
            uri: Uri,
            projection: Array<out String>?,
            selection: String?,
            selectionArgs: Array<out String>?,
            sortOrder: String?,
        ): Cursor = MatrixCursor(columns).apply { rows.forEach { addRow(it) } }

        override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor? = openFileResult?.invoke()
        override fun getType(uri: Uri): String? = null
        override fun insert(uri: Uri, values: ContentValues?): Uri? = null
        override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0
        override fun update(
            uri: Uri,
            values: ContentValues?,
            selection: String?,
            selectionArgs: Array<out String>?,
        ): Int = 0
    }

    @Test
    fun `media probe reads display name and size from query results`() = runBlocking {
        registerProvider(
            "test.probe.full",
            ProbeProvider(
                columns = arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE),
                rows = listOf(arrayOf<Any?>("film.mp4", 1234L)),
            ),
        )

        val info = MediaProbe.probe(
            context,
            Uri.parse("content://test.probe.full/1"),
            displayName = null,
        )

        assertNotNull(info)
        assertEquals("film.mp4", info?.name)
        assertEquals(1234L, info?.sizeBytes)
        assertNull(info?.sha256)
    }

    @Test
    fun `media probe returns null for empty missing-column and nameless results`() = runBlocking {
        registerProvider(
            "test.probe.empty",
            ProbeProvider(
                columns = arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE),
                rows = emptyList(),
            ),
        )
        assertNull(
            MediaProbe.probe(
                context,
                Uri.parse("content://test.probe.empty/1"),
                displayName = null,
            ),
        )

        registerProvider(
            "test.probe.nocolumns",
            ProbeProvider(columns = arrayOf("other"), rows = listOf(arrayOf<Any?>("value"))),
        )
        assertNull(
            MediaProbe.probe(
                context,
                Uri.parse("content://test.probe.nocolumns/1"),
                displayName = null,
            ),
        )

        registerProvider(
            "test.probe.nullsize",
            ProbeProvider(
                columns = arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE),
                rows = listOf(arrayOf<Any?>("film.mp4", null)),
            ),
        )
        val namelessSize = MediaProbe.probe(
            context,
            Uri.parse("content://test.probe.nullsize/1"),
            displayName = null,
        )
        assertEquals("film.mp4", namelessSize?.name)
        assertNull(namelessSize?.sizeBytes)
    }

    @Test
    fun `sha256 returns null when input stream cannot be opened`() = runBlocking {
        registerProvider(
            "test.probe.sha",
            ProbeProvider(
                columns = arrayOf(OpenableColumns.DISPLAY_NAME),
                rows = emptyList(),
                openFileResult = { null },
            ),
        )

        assertNull(MediaProbe.sha256(context, Uri.parse("content://test.probe.sha/1")))
    }

    private class ImageProvider(
        private val fileFor: (Int) -> File?,
    ) : ContentProvider() {
        var opens = 0
        override fun onCreate() = true

        override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor? {
            val call = ++opens
            val target = fileFor(call) ?: return null
            return ParcelFileDescriptor.open(target, ParcelFileDescriptor.MODE_READ_ONLY)
        }

        override fun query(
            uri: Uri,
            projection: Array<out String>?,
            selection: String?,
            selectionArgs: Array<out String>?,
            sortOrder: String?,
        ): Cursor? = null

        override fun getType(uri: Uri): String? = null
        override fun insert(uri: Uri, values: ContentValues?): Uri? = null
        override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0
        override fun update(
            uri: Uri,
            values: ContentValues?,
            selection: String?,
            selectionArgs: Array<out String>?,
        ): Int = 0
    }

    private fun bitmapBytes(width: Int, height: Int, quality: Int = 95): ByteArray {
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        val pixels = IntArray(width * height) { index ->
            val x = index % width
            val y = index / width
            ((x * 37) and 0xFF) shl 16 or (((y * 53) and 0xFF) shl 8) or ((x + y) and 0xFF) or -0x1000000
        }
        bitmap.setPixels(pixels, 0, width, 0, 0, width, height)
        val out = ByteArrayOutputStream()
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

    private fun writeImage(name: String, bytes: ByteArray): File = File(folder.root, name).apply { writeBytes(bytes) }

    private fun decoded(encoded: String?): Bitmap {
        val bytes = Base64.decode(checkNotNull(encoded), Base64.NO_WRAP)
        return checkNotNull(BitmapFactory.decodeByteArray(bytes, 0, bytes.size))
    }

    @Test
    fun `image compressor rejects open errors tall images oversized pixels and zero dimensions`() {
        registerProvider(
            "test.image.reject",
            ImageProvider { throw FileNotFoundException("cannot open") },
        )
        assertNull(
            ImageCompressor.toBase64Jpeg(
                context,
                Uri.parse("content://test.image.reject/1"),
            ),
        )

        val tall = writeImage(
            "tall.jpg",
            jpegWithSofDimensions(bitmapBytes(16, 16), width = 1, height = 20_001),
        )
        assertNull("side over 20000 px must be rejected", ImageCompressor.toBase64Jpeg(context, Uri.fromFile(tall)))

        val pixels = writeImage(
            "pixels.jpg",
            jpegWithSofDimensions(bitmapBytes(16, 16), width = 10_000, height = 9_000),
        )
        assertNull("over 80M pixels must be rejected", ImageCompressor.toBase64Jpeg(context, Uri.fromFile(pixels)))

        val zeroHeight = writeImage(
            "zero-height.jpg",
            jpegWithSofDimensions(bitmapBytes(16, 16), width = 16, height = 0),
        )
        assertNull(ImageCompressor.toBase64Jpeg(context, Uri.fromFile(zeroHeight)))
    }

    @Test
    fun `image compressor decodes one stable snapshot when the provider changes on a later open`() {
        val source = writeImage("decode-source.jpg", bitmapBytes(48, 24))

        val throwing = ImageProvider { call ->
            if (call == 2) throw FileNotFoundException("decode failed")
            source
        }
        registerProvider("test.image.decodefail", throwing)
        val firstSnapshot = decoded(ImageCompressor.toBase64Jpeg(context, Uri.parse("content://test.image.decodefail/1")))
        assertEquals(48, firstSnapshot.width)
        assertEquals(24, firstSnapshot.height)
        firstSnapshot.recycle()
        assertEquals(1, throwing.opens)

        val missing = ImageProvider { call -> if (call == 2) null else source }
        registerProvider("test.image.decodemissing", missing)
        val secondSnapshot = decoded(ImageCompressor.toBase64Jpeg(context, Uri.parse("content://test.image.decodemissing/1")))
        assertEquals(48, secondSnapshot.width)
        assertEquals(24, secondSnapshot.height)
        secondSnapshot.recycle()
        assertEquals(1, missing.opens)
    }

    @Test
    fun `image compressor samples asymmetric images and fails when the byte budget is impossible`() {
        val wide = writeImage("wide-sample.jpg", bitmapBytes(400, 10))
        val wideResult = decoded(ImageCompressor.toBase64Jpeg(context, Uri.fromFile(wide), maxSide = 32, maxBytes = 180_000))
        assertTrue(maxOf(wideResult.width, wideResult.height) <= 32)
        assertTrue(wideResult.width > 0 && wideResult.height > 0)
        wideResult.recycle()

        val tall = writeImage("tall-sample.jpg", bitmapBytes(10, 400))
        val tallResult = decoded(ImageCompressor.toBase64Jpeg(context, Uri.fromFile(tall), maxSide = 32, maxBytes = 180_000))
        assertTrue(maxOf(tallResult.width, tallResult.height) <= 32)
        assertTrue(tallResult.width > 0 && tallResult.height > 0)
        tallResult.recycle()

        val budget = writeImage("budget-impossible.jpg", bitmapBytes(32, 32))
        assertNull(
            "a one-byte budget exhausts every JPEG quality",
            ImageCompressor.toBase64Jpeg(context, Uri.fromFile(budget), maxSide = 32, maxBytes = 1),
        )
    }
}
