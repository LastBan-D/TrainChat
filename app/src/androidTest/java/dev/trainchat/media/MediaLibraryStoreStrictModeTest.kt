package dev.trainchat.media

import android.net.Uri
import android.os.StrictMode
import androidx.test.platform.app.InstrumentationRegistry
import dev.trainchat.proto.MediaInfo
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertTrue
import org.junit.Test

class MediaLibraryStoreStrictModeTest {
    @Test
    fun `media metadata updates and persistence do not perform disk work on main`() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        MediaLibraryStore.resetForTests()
        context.getSharedPreferences("trainchat_library", 0).edit().clear().commit()
        MediaLibraryStore.initAsync(context)
        withTimeout(5_000) { MediaLibraryStore.loaded.first { it } }

        val uri = Uri.parse("content://dev.trainchat.test/video/1")
        val priorPolicy = arrayOfNulls<StrictMode.ThreadPolicy>(1)
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            priorPolicy[0] = StrictMode.getThreadPolicy()
            StrictMode.setThreadPolicy(
                StrictMode.ThreadPolicy.Builder()
                    .detectDiskReads()
                    .detectDiskWrites()
                    .penaltyDeath()
                    .build(),
            )
            try {
                MediaLibraryStore.upsertInfo(uri, "movie.mp4", MediaInfo(sizeBytes = 10L))
                MediaLibraryStore.markPlayed(uri, atMillis = 123L)
            } finally {
                StrictMode.setThreadPolicy(checkNotNull(priorPolicy[0]))
            }
        }

        withTimeout(5_000) {
            while (withContext(Dispatchers.IO) {
                    context.getSharedPreferences("trainchat_library", 0)
                        .getString("movies_json", null)
                        ?.contains("content://dev.trainchat.test/video/1") != true
                }
            ) {
                delay(20)
            }
        }
        val persisted = MediaLibraryStore.movies.value.single { it.uri == uri.toString() }
        assertTrue(persisted.lastPlayedAt == 123L)
    }
}
