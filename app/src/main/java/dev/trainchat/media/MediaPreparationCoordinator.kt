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
    private val resumePosition: (String, String?) -> Long,
    private val saveResumePosition: (String, String?, Long) -> Unit,
    /**
     * Identity-aware resume callbacks. They key the position by URI, confirmed
     * content revision and confirmed SHA-256; [Boolean] forbids legacy migration
     * when the transition is already known to replace content at the same URI.
     * When omitted, the old revision-only callbacks are used and replace
     * transitions fail closed (start fresh) instead of inheriting the old slot.
     */
    private val resumePositionFor: ((String, String?, String?, Boolean) -> Long)? = null,
    private val saveResumePositionFor: ((String, String?, String?, Long) -> Unit)? = null,
    private val playbackPosition: (ExoPlayer) -> Long =
        { runCatching { it.currentPosition }.getOrDefault(-1L) },
    private val playbackDuration: (ExoPlayer) -> Long =
        { runCatching { it.duration }.getOrDefault(0L) },
) {
    private val identityCallbacksAvailable: Boolean
        get() = resumePositionFor != null && saveResumePositionFor != null

    private fun readResumePosition(uri: String, revision: String?, sha: String?, migrateLegacy: Boolean): Long {
        val identityRead = resumePositionFor
        return identityRead?.invoke(uri, revision, sha, migrateLegacy) ?: resumePosition(uri, revision)
    }

    private fun writeResumePosition(uri: String, revision: String?, sha: String?, positionMs: Long) {
        val save = saveResumePositionFor
        if (save != null) {
            save(uri, revision, sha, positionMs)
        } else {
            saveResumePosition(uri, revision, positionMs)
        }
    }
    private data class SelectionSnapshot(
        val uri: Uri?,
        val generation: Long,
        val name: String?,
        val player: ExoPlayer?,
        val revision: String?,
        val sha256: String?,
    )

    private var boundPlayer: ExoPlayer? = null
    private var boundUri: String? = null
    private var boundGeneration: Long? = null
    private var boundRevision: String? = null
    private var boundSha256: String? = null

    fun start() {
        scope.launch {
            combine(
                MovieSelectionStore.uri,
                MovieSelectionStore.contentGeneration,
                MovieSelectionStore.name,
                PlaybackController.player,
                combine(MovieSelectionStore.contentRevision, MovieSelectionStore.info) { revision, info ->
                    revision to info?.sha256?.trim()?.lowercase()?.takeIf { it.isNotBlank() }
                },
            ) { uri, generation, name, player, identity ->
                SelectionSnapshot(uri, generation, name, player, identity.first, identity.second)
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
        val sha = snapshot.sha256
        val samePlayerSameUri = boundPlayer === player && boundUri == uriString
        if (isSameContent(samePlayerSameUri, snapshot, sha)) {
            // Metadata-only rename or first revision/hash confirmation for the
            // already submitted item: never resubmit or restart playback.
            updateTitle(player, uri, snapshot.name)
            refineSameContent(uriString, snapshot, sha)
            return
        }
        applyChangedContent(player, uri, uriString, snapshot, sha, samePlayerSameUri)
    }

    private fun updateTitle(player: ExoPlayer, uri: Uri, name: String?) {
        val item = player.currentMediaItem ?: return
        if (item.localConfiguration?.uri != uri || name.isNullOrBlank() || item.mediaMetadata.title == name) return
        val metadata = item.mediaMetadata.buildUpon().setTitle(name).build()
        player.replaceMediaItem(player.currentMediaItemIndex, item.buildUpon().setMediaMetadata(metadata).build())
    }

    private fun isSameContent(
        samePlayerSameUri: Boolean,
        snapshot: SelectionSnapshot,
        sha: String?,
    ): Boolean {
        val shaReplaced = boundSha256 != null && sha != null && boundSha256 != sha
        return samePlayerSameUri &&
            boundGeneration == snapshot.generation &&
            !shaReplaced
    }

    private fun refineSameContent(uriString: String, snapshot: SelectionSnapshot, sha: String?) {
        val revisionLearned = boundRevision == null && snapshot.revision != null
        val shaLearned = boundSha256 == null && sha != null
        if (snapshot.revision != null) boundRevision = snapshot.revision
        if (sha != null) boundSha256 = sha
        boundGeneration = snapshot.generation
        // Migrate legacy slots only when the revision refinement did not also
        // bring a brand-new hash: an unconfirmed legacy position must not be
        // relabelled under a freshly verified SHA that may belong to a
        // replacement file. Normal legacy positions are rewritten on the next save.
        if (shaLearned && PlaybackController.awaitingResumeHash) {
            PlaybackController.awaitingResumeHash = false
            val player = snapshot.player
            val soloResume = identityCallbacksAvailable && !isConnected()
            if (soloResume &&
                player != null &&
                PlaybackController.ownsResumePosition(player, uriString, snapshot.generation)
            ) {
                val exact = readResumePosition(uriString, boundRevision, sha, migrateLegacy = false)
                if (exact > 0L) player.seekTo(exact)
            }
        }
        if (revisionLearned && !shaLearned && !isConnected()) {
            runCatching { readResumePosition(uriString, boundRevision, boundSha256, migrateLegacy = true) }
        }
    }

    private fun applyChangedContent(
        player: ExoPlayer,
        uri: Uri,
        uriString: String,
        snapshot: SelectionSnapshot,
        sha: String?,
        samePlayerSameUri: Boolean,
    ) {
        val shaReplaced = samePlayerSameUri &&
            boundSha256 != null &&
            sha != null &&
            boundSha256 != sha
        val contentChangedAtSameUri = samePlayerSameUri &&
            (
                boundGeneration != snapshot.generation ||
                    shaReplaced
                )
        val startFresh = contentChangedAtSameUri &&
            (
                identitySlotMatches(samePlayerSameUri, snapshot, sha) ||
                    collisionWithoutIdentityCallbacks(contentChangedAtSameUri, sha)
                )
        val startPositionMs = when {
            isConnected() -> 0L
            startFresh -> 0L
            else -> readResumePosition(
                uriString,
                snapshot.revision,
                sha,
                migrateLegacy = !contentChangedAtSameUri,
            )
        }
        persistOldOrFreshResume(
            player = player,
            uriString = uriString,
            snapshot = snapshot,
            sha = sha,
            contentChangedAtSameUri = contentChangedAtSameUri,
            startFresh = startFresh,
            startPositionMs = startPositionMs,
        )
        val submitted = PlaybackController.submit(
            player = player,
            uri = uriString,
            contentGeneration = snapshot.generation,
            title = snapshot.name,
            startPositionMs = startPositionMs,
            contentRevision = snapshot.revision,
            sha256 = sha,
        )
        if (submitted) {
            if (isConnected() || startFresh) PlaybackController.awaitingResumeHash = false
            bind(player, uriString, snapshot, sha)
            markPlayed(uri)
        } else if (isSubmittedSameItem(player, uriString, snapshot.generation)) {
            // Same item was already submitted (for example only revision/gen
            // metadata changed after a lost combination) — keep the binding in
            // sync instead of leaving boundRevision/boundGeneration stale.
            bind(player, uriString, snapshot, sha ?: boundSha256)
            markPlayed(uri)
        }
    }

    private fun identitySlotMatches(
        samePlayerSameUri: Boolean,
        snapshot: SelectionSnapshot,
        sha: String?,
    ): Boolean = samePlayerSameUri &&
        boundRevision == snapshot.revision &&
        boundSha256 == sha

    // With only revision-keyed callbacks a replaced SHA cannot get its own
    // slot: treat it as an ambiguous slot and start fresh.
    private fun collisionWithoutIdentityCallbacks(contentChangedAtSameUri: Boolean, sha: String?): Boolean {
        val replacedWithoutIdentity = boundSha256 != sha && !identityCallbacksAvailable
        return contentChangedAtSameUri && replacedWithoutIdentity
    }

    private fun persistOldOrFreshResume(
        player: ExoPlayer,
        uriString: String,
        snapshot: SelectionSnapshot,
        sha: String?,
        contentChangedAtSameUri: Boolean,
        startFresh: Boolean,
        startPositionMs: Long,
    ) {
        // Old content had no confirmed hash while the new one has it: never save
        // the old weak slot (it could later migrate into the new SHA identity).
        val cleanStaleLegacyForNewSha = contentChangedAtSameUri && boundSha256 == null && sha != null
        if (startFresh) {
            // Unknown/unchanged hash and revision with different content: do not
            // carry the old position into the new content, and overwrite the
            // ambiguous slot so a later solo launch also starts fresh.
            writeResumePosition(uriString, snapshot.revision, sha, 0L)
            return
        }
        if (cleanStaleLegacyForNewSha && startPositionMs == 0L) {
            // No own position for the new confirmed content: write 0 into its
            // slot, which also removes legacy weak keys from the old content.
            writeResumePosition(uriString, snapshot.revision, sha, 0L)
        }
        if (boundPlayer === player && boundUri != null && !cleanStaleLegacyForNewSha) {
            saveBoundPosition(player)
        }
    }

    private fun isSubmittedSameItem(player: ExoPlayer, uri: String, generation: Long): Boolean = PlaybackController.peek() === player &&
        PlaybackController.submittedContent.value == PlaybackController.PreparedContent(uri, generation)

    private fun bind(
        player: ExoPlayer,
        uri: String,
        snapshot: SelectionSnapshot,
        sha: String?,
    ) {
        boundPlayer = player
        boundUri = uri
        boundGeneration = snapshot.generation
        boundRevision = snapshot.revision
        boundSha256 = sha
    }

    private fun clearBinding() {
        saveBoundPosition(boundPlayer)
        boundPlayer = null
        boundUri = null
        boundGeneration = null
        boundRevision = null
        boundSha256 = null
    }

    private fun saveBoundPosition(player: ExoPlayer?) {
        val uri = boundUri ?: return
        val generation = boundGeneration ?: return
        if (player == null || !PlaybackController.ownsResumePosition(player, uri, generation)) return
        val duration = playbackDuration(player)
        if (duration <= 0L) return
        val position = playbackPosition(player)
        if (position < 0L) return
        val save = if (position < duration - 5_000L) position else 0L
        writeResumePosition(uri, boundRevision, boundSha256, save)
    }
}
