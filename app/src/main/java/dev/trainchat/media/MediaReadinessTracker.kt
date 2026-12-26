package dev.trainchat.media

import androidx.media3.common.Player

/** A media item submission for the active player, distinct from a ready item. */
internal data class MediaRequest(
    val playerToken: Long,
    val requestId: Long,
    val uri: String,
    val contentGeneration: Long,
    val mediaId: String,
)

/** Content that reached readiness for the current player/item generation. */
internal data class ReadyContent(
    val uri: String,
    val contentGeneration: Long,
    val requestId: Long,
)

/**
 * Pure readiness state for the active player. A submitted item is not ready until the
 * active player reports READY for the exact media item, and callbacks from a retired
 * player or a replaced request are ignored.
 */
internal class MediaReadinessTracker {
    private var nextRequestId = 0L
    private var activePlayerToken = 0L
    private var submitted: MediaRequest? = null
    private var ready: MediaRequest? = null
    private var failed = false

    fun activatePlayer(token: Long) {
        activePlayerToken = token
        submitted = null
        ready = null
        failed = false
    }

    fun retirePlayer(token: Long) {
        if (token != activePlayerToken) return
        activePlayerToken = 0L
        submitted = null
        ready = null
        failed = false
    }

    fun submit(playerToken: Long, uri: String, contentGeneration: Long): MediaRequest? {
        if (playerToken == 0L || playerToken != activePlayerToken) return null
        nextRequestId += 1
        val request = MediaRequest(
            playerToken = playerToken,
            requestId = nextRequestId,
            uri = uri,
            contentGeneration = contentGeneration,
            mediaId = "tc-request-$nextRequestId",
        )
        submitted = request
        ready = null
        failed = false
        return request
    }

    fun submittedRequest(playerToken: Long): MediaRequest? = submitted?.takeIf {
        it.playerToken == playerToken && playerToken == activePlayerToken
    }

    fun readyContent(playerToken: Long): ReadyContent? = ready
        ?.takeIf { it.playerToken == playerToken && playerToken == activePlayerToken }
        ?.let { ReadyContent(it.uri, it.contentGeneration, it.requestId) }

    fun isReady(playerToken: Long, uri: String?, contentGeneration: Long): Boolean {
        val request = ready ?: return false
        return playerToken == activePlayerToken &&
            request.playerToken == playerToken &&
            request.uri == uri &&
            request.contentGeneration == contentGeneration
    }

    fun hasFailed(playerToken: Long): Boolean = failed &&
        submitted?.playerToken == playerToken &&
        playerToken == activePlayerToken

    fun onPlaybackStateChanged(
        playerToken: Long,
        reportedState: Int,
        actualState: Int,
        currentMediaId: String?,
        released: Boolean,
    ): ReadyContent? {
        if (playerToken != activePlayerToken || released) return readyContent(playerToken)
        val request = submitted ?: return null
        if (reportedState == Player.STATE_READY &&
            actualState == Player.STATE_READY &&
            currentMediaId == request.mediaId
        ) {
            ready = request
            failed = false
        }
        return readyContent(playerToken)
    }

    fun onPlayerError(playerToken: Long) {
        if (playerToken != activePlayerToken) return
        ready = null
        failed = true
    }

    fun onMediaItemTransition(playerToken: Long, currentMediaId: String?) {
        if (playerToken != activePlayerToken) return
        val request = submitted ?: return
        if (currentMediaId != request.mediaId) {
            ready = null
        }
    }

    fun retry(playerToken: Long): MediaRequest? {
        val request = submittedRequest(playerToken) ?: return null
        ready = null
        failed = false
        return request
    }
}
