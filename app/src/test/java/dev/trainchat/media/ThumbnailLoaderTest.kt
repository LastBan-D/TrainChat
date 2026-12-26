package dev.trainchat.media

import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ThumbnailLoaderTest {

    private lateinit var context: Context

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        ThumbnailLoader.resetForTests()
    }

    @After
    fun tearDown() {
        ThumbnailLoader.resetForTests()
    }

    private fun bitmap(width: Int = 32, height: Int = 32): Bitmap = Bitmap.createBitmap(
        width,
        height,
        Bitmap.Config.ARGB_8888,
    )

    @Test
    fun `invalidate drops only target uri and bumps only its version`() = runBlocking {
        val decoded = mutableListOf<String>()
        ThumbnailLoader.decode = { _, uri ->
            decoded += uri.toString()
            bitmap()
        }
        val a = Uri.parse("content://test/a")
        val b = Uri.parse("content://test/b")
        val aFlow = ThumbnailLoader.version(a)
        val bFlow = ThumbnailLoader.version(b)
        val aVersion = aFlow.value
        val bVersion = bFlow.value

        val bitmapA = ThumbnailLoader.load(context, a, "rev-1")
        val bitmapB = ThumbnailLoader.load(context, b, "rev-1")
        assertNotNull(bitmapA)
        assertNotNull(bitmapB)
        assertSame(bitmapA, ThumbnailLoader.cached(a, "rev-1"))
        assertSame(bitmapB, ThumbnailLoader.cached(b, "rev-1"))

        ThumbnailLoader.invalidate(a)

        assertEquals(aVersion + 1, aFlow.value)
        assertEquals("other URI version must not change", bVersion, bFlow.value)
        assertNull("invalidated URI cache entry is dropped", ThumbnailLoader.cached(a, "rev-1"))
        assertSame("other URI cache entry is preserved", bitmapB, ThumbnailLoader.cached(b, "rev-1"))

        val reloaded = ThumbnailLoader.load(context, a, "rev-1")
        assertNotNull(reloaded)
        assertEquals(listOf(a.toString(), b.toString(), a.toString()), decoded)
        assertEquals(2, decoded.count { it == a.toString() })
        assertEquals(1, decoded.count { it == b.toString() })
    }

    @Test
    fun `in-flight load after invalidation does not cache stale bitmap`() = runBlocking {
        val started = CompletableDeferred<Unit>()
        val gate = CompletableDeferred<Unit>()
        val stale = bitmap()
        val fresh = bitmap()
        var calls = 0
        ThumbnailLoader.decode = { _, _ ->
            calls += 1
            if (calls == 1) {
                started.complete(Unit)
                gate.await()
                stale
            } else {
                fresh
            }
        }
        val uri = Uri.parse("content://test/race")

        val job = async(Dispatchers.Default) {
            ThumbnailLoader.load(context, uri, "rev-1")
        }
        started.await()
        ThumbnailLoader.invalidate(uri)
        gate.complete(Unit)
        val staleResult = job.await()

        assertNull("an invalidated load cannot display an old preview", staleResult)
        assertNull("stale bitmap must never be published under the new version", ThumbnailLoader.cached(uri, "rev-1"))
        assertEquals(0, ThumbnailLoader.cacheSizeBytesForTests())

        val freshResult = ThumbnailLoader.load(context, uri, "rev-1")
        assertSame(fresh, freshResult)
        assertSame(fresh, ThumbnailLoader.cached(uri, "rev-1"))
        assertEquals(2, calls)
    }

    @Test
    fun `cache budget evicts least recently used thumbnails`() = runBlocking {
        ThumbnailLoader.decode = { _, _ -> bitmap(512, 512) }
        val uris = (0 until 5).map { Uri.parse("content://test/budget/$it") }

        uris.forEach { uri ->
            assertNotNull(ThumbnailLoader.load(context, uri, "rev"))
        }

        assertTrue(
            "cache must stay within the documented 4 MiB budget",
            ThumbnailLoader.cacheSizeBytesForTests() <= 4 * 1024 * 1024,
        )
        assertNull("oldest entry is evicted", ThumbnailLoader.cached(uris.first(), "rev"))
        assertNotNull("newest entry stays cached", ThumbnailLoader.cached(uris.last(), "rev"))
    }

    @Test
    fun `content revision changes the cache key`() = runBlocking {
        val decoded = mutableListOf<String>()
        ThumbnailLoader.decode = { _, _ ->
            decoded += "decode"
            bitmap()
        }
        val uri = Uri.parse("content://test/revision")

        val first = ThumbnailLoader.load(context, uri, "rev-1")
        val second = ThumbnailLoader.load(context, uri, "rev-2")

        assertSame(first, ThumbnailLoader.cached(uri, "rev-1"))
        assertSame(second, ThumbnailLoader.cached(uri, "rev-2"))
        assertEquals(2, decoded.size)
    }
}
