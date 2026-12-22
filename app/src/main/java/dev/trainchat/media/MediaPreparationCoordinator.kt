package dev.trainchat.media

import android.net.Uri
import androidx.media3.exoplayer.ExoPlayer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch

/**
 * App-lifetime owner of media binding. PlayerScreen only displays the active player;
 * selecting or replacing a movie while Chat, Library or SystemUI controls are visible
 * still submits the new URI and content generation to the active player.
 */
internal class MediaPreparationCoordinator(
    private val scope: CoroutineScope,
    private val isConnected: () -> Boolean,
    private val markPlayed: (Uri) -> Unit,
    private val resumePosition: (String) -> Long,
    private val saveResumePosition: (String, Long) -> Unit,
) {
    private data class SelectionSnapshot(
        val uri: Uri?,
        val generation: Long,
        val name: String?,
        val player: ExoPlayer?,
    )

    private var boundPlayer: ExoPlayer? = null
    private var boundUri: String? = null
    private var boundGeneration: Long? = null

    fun start() {
        scope.launch {
            combine(
                MovieSelectionStore.uri,
                MovieSelectionStore.contentGeneration,
                MovieSelectionStore.name,
                PlaybackController.player,
            ) { uri, generation, name, player ->
                SelectionSnapshot(uri, generation, name, player)
            }.collect(::apply)
        }
        scope.launch {
            PlaybackController.player.collect { player ->
                if (boundPlayer != null && boundPlayer !== player) {
                    clearBinding()
                }
            }
        }
    }

    private fun apply(snapshot: SelectionSnapshot) {
        val player = snapshot.player
        val uri = snapshot.uri
        if (player == null || uri == null) {
            if (boundPlayer != null) clearBinding()
            return
        }
        val uriString = uri.toString()
        val sameBinding = boundPlayer === player &&
            boundUri == uriString &&
            boundGeneration == snapshot.generation
        if (sameBinding) {
            // Metadata-only rename: keep the media item, position and prepared state.
            return
        }
        if (boundPlayer === player && boundUri != null) {
            saveBoundPosition(player)
        }
        val startPositionMs = if (!isConnected()) resumePosition(uriString) else 0L
        val submitted = PlaybackController.submit(
            player = player,
            uri = uriString,
            contentGeneration = snapshot.generation,
            title = snapshot.name,
            startPositionMs = startPositionMs,
        )
        if (submitted) {
            boundPlayer = player
            boundUri = uriString
            boundGeneration = snapshot.generation
            markPlayed(uri)
        }
    }

    private fun clearBinding() {
        saveBoundPosition(boundPlayer)
        boundPlayer = null
        boundUri = null
        boundGeneration = null
    }

    private fun saveBoundPosition(player: ExoPlayer?) {
        val uri = boundUri ?: return
        if (player == null || player !== PlaybackController.peek()) return
        val duration = runCatching { player.duration }.getOrDefault(0L)
        val position = runCatching { player.currentPosition }.getOrDefault(0L)
        val save = if (duration > 0 && position < duration - 5_000L) position else 0L
        saveResumePosition(uri, save)
    }
}
