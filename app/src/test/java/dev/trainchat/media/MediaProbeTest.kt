package dev.trainchat.media

import android.content.Context
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import java.io.File
import java.security.MessageDigest
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Регрессия A6b: выбор через picker обязан считать SHA-256, иначе ломаются
 * выбор фильма по хешу и проверка «файлы отличаются».
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class MediaProbeTest {

    @Test
    fun sha256ComputesOnlyWhenRequested() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val file = File.createTempFile("trainchat-probe", ".mp4")
        try {
            file.writeBytes(ByteArray(4096) { (it % 251).toByte() })
            val uri = Uri.fromFile(file)
            val expected = MessageDigest.getInstance("SHA-256")
                .digest(file.readBytes())
                .joinToString("") { "%02x".format(it) }

            val withHash = MediaProbe.probe(context, uri, "film.mp4", computeSha256 = true)
            assertEquals("film.mp4", withHash?.name)
            assertEquals(expected, withHash?.sha256)

            val withoutHash = MediaProbe.probe(context, uri, "film.mp4")
            assertEquals("film.mp4", withoutHash?.name)
            assertNull(withoutHash?.sha256)
        } finally {
            file.delete()
        }
    }
}
