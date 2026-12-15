package dev.trainchat.ui.player

/** Player-side decisions kept separate from Media3 listener registration for deterministic tests. */
internal data class PlaybackEndPolicy(
    val restartLocalPlayer: Boolean,
    val publishHostRestart: Boolean,
)

internal fun playbackEndPolicy(isConnected: Boolean, isHost: Boolean) = PlaybackEndPolicy(
    restartLocalPlayer = !isConnected || isHost,
    publishHostRestart = isConnected && isHost,
)

internal enum class PlaybackSeekRoute { HostAnchor, GuestCommand }

internal fun playbackSeekRoute(isHost: Boolean): PlaybackSeekRoute = when {
    isHost -> PlaybackSeekRoute.HostAnchor
    else -> PlaybackSeekRoute.GuestCommand
}
