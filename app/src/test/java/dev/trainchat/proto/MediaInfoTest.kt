package dev.trainchat.proto

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MediaInfoTest {

    @Test
    fun `same size and duration is treated as same file`() {
        val local = MediaInfo(name = "a.mp4", sizeBytes = 100, durationMs = 1_000)
        val remote = MediaInfo(name = "b.mp4", sizeBytes = 100, durationMs = 1_000)

        assertTrue(local.sameAs(remote))
    }

    @Test
    fun `different size is a mismatch`() {
        val local = MediaInfo(name = "a.mp4", sizeBytes = 100, durationMs = 1_000)
        val remote = MediaInfo(name = "a.mp4", sizeBytes = 200, durationMs = 1_000)

        assertFalse(local.sameAs(remote))
    }

    @Test
    fun `different duration is a mismatch`() {
        val local = MediaInfo(name = "a.mp4", sizeBytes = 100, durationMs = 1_000)
        val remote = MediaInfo(name = "a.mp4", sizeBytes = 100, durationMs = 2_000)

        assertFalse(local.sameAs(remote))
    }

    @Test
    fun `sha wins when both sides have it`() {
        val local = MediaInfo(name = "a.mp4", sizeBytes = 100, sha256 = "aaa")
        val remote = MediaInfo(name = "b.mp4", sizeBytes = 100, sha256 = "bbb")

        assertFalse(local.sameAs(remote))
    }
}
