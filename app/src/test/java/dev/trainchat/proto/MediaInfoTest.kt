package dev.trainchat.proto

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MediaInfoTest {

    @Test
    fun `same size and duration without a fingerprint is insufficient`() {
        val local = MediaInfo(name = "a.mp4", sizeBytes = 100, durationMs = 1_000)
        val remote = MediaInfo(name = "a.mp4", sizeBytes = 100, durationMs = 1_000)

        assertEquals(MediaCompatibility.InsufficientMetadata, mediaCompatibility(local, remote))
        assertFalse(mediaSyncAllowed(local, remote))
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

    @Test
    fun `known fingerprints mismatch even with equal size and same title`() {
        val local = MediaInfo(name = "film.mp4", sizeBytes = 100, durationMs = 1_000, sha256 = "a".repeat(64))
        val remote = MediaInfo(name = "film.mp4", sizeBytes = 100, durationMs = 1_000, sha256 = "b".repeat(64))

        assertEquals(MediaCompatibility.Mismatch, mediaCompatibility(local, remote))
        assertFalse(mediaSyncAllowed(local, remote))
    }

    @Test
    fun `matching fingerprints allow synchronization`() {
        val local = MediaInfo(name = "a.mp4", sizeBytes = 100, sha256 = "same")
        val remote = MediaInfo(name = "renamed.mp4", sizeBytes = 999, sha256 = "same")

        assertEquals(MediaCompatibility.Match, mediaCompatibility(local, remote))
        assertTrue(mediaSyncAllowed(local, remote))
    }

    @Test
    fun `legacy metadata can reject mismatches but cannot authorize synchronization`() {
        val local = MediaInfo(name = "a.mp4", sizeBytes = 100, durationMs = 1_000)
        val remote = MediaInfo(name = "a.mp4", sizeBytes = 100, durationMs = 1_000)

        assertEquals(MediaCompatibility.InsufficientMetadata, mediaCompatibility(local, remote))
        assertFalse(mediaSyncAllowed(local, remote))
        assertEquals(
            MediaCompatibility.Mismatch,
            mediaCompatibility(local, remote.copy(sizeBytes = 200)),
        )
        assertEquals(
            MediaCompatibility.Mismatch,
            mediaCompatibility(local, remote.copy(name = "b.mp4")),
        )
        assertEquals(
            MediaCompatibility.Mismatch,
            mediaCompatibility(local, remote.copy(durationMs = 2_000)),
        )
    }

    @Test
    fun `insufficient metadata is distinct from known match and mismatch`() {
        assertEquals(
            MediaCompatibility.InsufficientMetadata,
            mediaCompatibility(null, MediaInfo(name = "a.mp4")),
        )
        assertEquals(
            MediaCompatibility.InsufficientMetadata,
            mediaCompatibility(MediaInfo(sha256 = "hash"), null),
        )
        assertEquals(
            MediaCompatibility.InsufficientMetadata,
            mediaCompatibility(MediaInfo(), MediaInfo()),
        )
        assertFalse(mediaSyncAllowed(MediaInfo(), MediaInfo()))
    }
}
