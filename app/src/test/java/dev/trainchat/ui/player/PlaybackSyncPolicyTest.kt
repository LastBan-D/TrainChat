package dev.trainchat.ui.player

import dev.trainchat.proto.MediaCompatibility
import dev.trainchat.proto.MediaInfo
import dev.trainchat.proto.mediaCompatibility
import dev.trainchat.proto.mediaSyncAllowed
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PlaybackSyncPolicyTest {

    @Test
    fun `connected host restarts ended player and publishes the restart`() {
        assertEquals(
            PlaybackEndPolicy(restartLocalPlayer = true, publishHostRestart = true),
            playbackEndPolicy(isConnected = true, isHost = true),
        )
    }

    @Test
    fun `connected guest waits for host at end of media`() {
        val policy = playbackEndPolicy(isConnected = true, isHost = false)
        assertFalse(policy.restartLocalPlayer)
        assertFalse(policy.publishHostRestart)
    }

    @Test
    fun `disconnected player restarts locally without publishing`() {
        val hostPolicy = playbackEndPolicy(isConnected = false, isHost = true)
        val guestPolicy = playbackEndPolicy(isConnected = false, isHost = false)
        assertTrue(hostPolicy.restartLocalPlayer)
        assertTrue(guestPolicy.restartLocalPlayer)
        assertFalse(hostPolicy.publishHostRestart)
        assertFalse(guestPolicy.publishHostRestart)
    }

    @Test
    fun `seek route follows host and guest roles`() {
        assertEquals(PlaybackSeekRoute.HostAnchor, playbackSeekRoute(isHost = true))
        assertEquals(PlaybackSeekRoute.GuestCommand, playbackSeekRoute(isHost = false))
    }

    @Test
    fun `remote sync policy blocks mismatched known fingerprints and missing metadata`() {
        val sameTitleA = MediaInfo(name = "movie.mp4", sizeBytes = 10, sha256 = "a".repeat(64))
        val sameTitleB = MediaInfo(name = "movie.mp4", sizeBytes = 10, sha256 = "b".repeat(64))
        val legacyA = MediaInfo(name = "movie.mp4", sizeBytes = 10)
        val legacyB = MediaInfo(name = "movie.mp4", sizeBytes = 10)

        assertEquals(MediaCompatibility.Mismatch, mediaCompatibility(sameTitleA, sameTitleB))
        assertFalse(mediaSyncAllowed(sameTitleA, sameTitleB))
        assertEquals(MediaCompatibility.Match, mediaCompatibility(sameTitleA, sameTitleA.copy(name = "renamed")))
        assertFalse(mediaSyncAllowed(legacyA, legacyB))
        assertFalse(mediaSyncAllowed(legacyA, legacyB.copy(sizeBytes = 11)))
        assertFalse(mediaSyncAllowed(null, legacyA))
        assertFalse(mediaSyncAllowed(MediaInfo(), MediaInfo()))
    }
}
