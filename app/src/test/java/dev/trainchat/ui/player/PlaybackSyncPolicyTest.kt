package dev.trainchat.ui.player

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
}
