package dev.trainchat.media

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import androidx.annotation.OptIn
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.session.CommandButton
import androidx.media3.session.MediaSession
import dev.trainchat.MainActivity
import dev.trainchat.R
import dev.trainchat.data.SettingsStore
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Плеер живёт на уровне приложения, а не внутри PlayerScreen.
 *
 * Владелец ресурсов — [dev.trainchat.service.PlaybackService]: он держит
 * MediaSession и переводит процесс в foreground mediaPlayback, пока идёт
 * воспроизведение. [release] явно освобождает ExoPlayer и MediaSession
 * (кнопка «Стоп», завершение сервиса).
 */
@OptIn(UnstableApi::class)
object PlaybackController {

    @Volatile
    private var instance: ExoPlayer? = null

    @Volatile
    private var session: MediaSession? = null

    /** Last start offset passed to a fresh [submit] request; test-visible. */
    @Volatile
    internal var lastSubmittedStartPositionMs: Long = 0L
        private set

    @Volatile
    var onStopRequested: (() -> Unit)? = null

    private val _generation = MutableStateFlow(0)
    private var nextPlayerToken = 0L
    private val readiness = MediaReadinessTracker()

    /** Меняется после [release], чтобы UI пересоздал привязанный к плееру экран. */
    val generation: StateFlow<Int> = _generation.asStateFlow()

    private val _player = MutableStateFlow<ExoPlayer?>(null)

    /** Текущий активный плеер; null после освобождения сервисом или SystemUI Stop. */
    val player: StateFlow<ExoPlayer?> = _player.asStateFlow()

    /** Content submitted to the active player, before it is known to be ready. */
    private val _submittedContent = MutableStateFlow<PreparedContent?>(null)
    val submittedContent: StateFlow<PreparedContent?> = _submittedContent.asStateFlow()

    /** Content generation that reached readiness for the current player/item. */
    internal var awaitingResumeHash = false

    private val _preparedContent = MutableStateFlow<PreparedContent?>(null)
    val preparedContent: StateFlow<PreparedContent?> = _preparedContent.asStateFlow()

    /** Confirmed content identity passed with the last accepted [submit]. */
    private data class SubmittedIdentity(
        val uri: String,
        val contentRevision: String?,
        val sha256: String?,
    )

    private var submittedIdentity: SubmittedIdentity? = null

    /** True after the active item failed to prepare; cleared by retry or replacement. */
    private val _playbackError = MutableStateFlow(false)
    val playbackError: StateFlow<Boolean> = _playbackError.asStateFlow()

    /** Bumped for every player/item binding so rendered-frame markers stay distinct. */
    private val _frameGeneration = MutableStateFlow(0L)
    val frameGeneration: StateFlow<Long> = _frameGeneration.asStateFlow()
    internal var renderedFrameGeneration: Long = -1L
        private set

    /**
     * Идентификатор текущего экземпляра ExoPlayer. Меняется только при создании
     * нового плеера или его освобождении, а не при смене media item, поэтому
     * отличает реальную замену экземпляра от новой генерации контента.
     */
    private val _playerToken = MutableStateFlow(0L)
    val playerToken: StateFlow<Long> = _playerToken.asStateFlow()

    data class PreparedContent(val uri: String, val contentGeneration: Long)

    private fun publishReady(content: ReadyContent?) {
        _preparedContent.value = content?.let { PreparedContent(it.uri, it.contentGeneration) }
    }

    /**
     * Binds [uri]/[contentGeneration] to the active player. The item is submitted
     * immediately, but it becomes ready only when the active player reports READY for
     * this exact request. A metadata-only change must not call this with a new title.
     *
     * @return true when a new media item was submitted and prepare() requested.
     */
    fun submit(
        player: ExoPlayer,
        uri: String,
        contentGeneration: Long,
        title: String? = null,
        startPositionMs: Long = 0L,
        contentRevision: String? = null,
        sha256: String? = null,
    ): Boolean = synchronized(this) {
        if (instance !== player) return false
        val token = nextPlayerToken
        val current = readiness.submittedRequest(token)
        val sameItem = current != null &&
            current.uri == uri &&
            current.contentGeneration == contentGeneration &&
            player.currentMediaItem?.mediaId == current.mediaId &&
            !readiness.hasFailed(token)
        if (sameItem) return false
        val request = readiness.submit(token, uri, contentGeneration) ?: return false
        val mediaItem = MediaItem.Builder()
            .setUri(uri)
            .setMediaId(request.mediaId)
            .setMediaMetadata(
                MediaMetadata.Builder().setTitle(title?.takeIf { it.isNotBlank() }).build(),
            )
            .build()
        _submittedContent.value = PreparedContent(uri, contentGeneration)
        submittedIdentity = SubmittedIdentity(
            uri = uri,
            contentRevision = contentRevision,
            sha256 = sha256?.trim()?.lowercase()?.takeIf { it.isNotBlank() },
        )
        _preparedContent.value = null
        _playbackError.value = false
        _frameGeneration.value += 1
        player.setMediaItem(mediaItem)
        lastSubmittedStartPositionMs = startPositionMs.coerceAtLeast(0L)
        if (startPositionMs > 0L) player.seekTo(startPositionMs)
        player.prepare()
        awaitingResumeHash = startPositionMs == 0L && sha256 == null
        true
    }

    /** Retries preparing the submitted item after a playback error. */
    fun retry(player: ExoPlayer): Boolean = synchronized(this) {
        if (instance !== player) return false
        if (readiness.retry(nextPlayerToken) == null) return false
        _preparedContent.value = null
        _playbackError.value = false
        player.prepare()
        true
    }

    fun isPreparedFor(player: ExoPlayer?, uri: String?, contentGeneration: Long): Boolean {
        if (player == null || uri == null) return false
        return synchronized(this) {
            instance === player &&
                readiness.isReady(nextPlayerToken, uri, contentGeneration) &&
                _preparedContent.value == PreparedContent(uri, contentGeneration)
        }
    }

    fun get(context: Context): ExoPlayer = synchronized(this) {
        instance ?: run {
            val player = ExoPlayer.Builder(context.applicationContext)
                // Звонок или системное уведомление со звуком должны ставить фильм
                // на паузу, а не играть «в трубку». Без этих флагов Media3 по
                // умолчанию не запрашивает audio focus и не реагирует на
                // отключение наушников (AUDIO_BECOMING_NOISY).
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(C.USAGE_MEDIA)
                        .setContentType(C.AUDIO_CONTENT_TYPE_MOVIE)
                        .build(),
                    /* handleAudioFocus = */
                    true,
                )
                .setHandleAudioBecomingNoisy(true)
                .build()
            val token = ++nextPlayerToken
            readiness.activatePlayer(token)
            instance = player
            _playerToken.value = token
            _submittedContent.value = null
            submittedIdentity = null
            _preparedContent.value = null
            _playbackError.value = false
            _frameGeneration.value += 1
            player.addListener(readinessListener(player, token))
            _player.value = player
            lastSubmittedStartPositionMs = 0L
            player
        }
    }

    private fun readinessListener(player: ExoPlayer, token: Long): Player.Listener = object : Player.Listener {
        override fun onRenderedFirstFrame() {
            if (instance === player && token == nextPlayerToken) renderedFrameGeneration = _frameGeneration.value
        }

        override fun onPlaybackStateChanged(playbackState: Int) {
            synchronized(this@PlaybackController) {
                if (instance !== player) return
                val actualState = runCatching { player.playbackState }.getOrDefault(Player.STATE_IDLE)
                val mediaId = runCatching { player.currentMediaItem?.mediaId }.getOrNull()
                publishReady(
                    readiness.onPlaybackStateChanged(
                        playerToken = token,
                        reportedState = playbackState,
                        actualState = actualState,
                        currentMediaId = mediaId,
                        released = false,
                    ),
                )
            }
        }

        override fun onPositionDiscontinuity(oldPosition: Player.PositionInfo, newPosition: Player.PositionInfo, reason: Int) {
            if (instance === player && reason == Player.DISCONTINUITY_REASON_SEEK) awaitingResumeHash = false
        }

        override fun onPlayerError(error: PlaybackException) {
            synchronized(this@PlaybackController) {
                if (instance !== player) return
                readiness.onPlayerError(token)
                _preparedContent.value = null
                _playbackError.value = true
            }
        }

        override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
            synchronized(this@PlaybackController) {
                if (instance !== player) return
                readiness.onMediaItemTransition(token, mediaItem?.mediaId)
                publishReady(readiness.readyContent(token))
            }
        }
    }

    /** Медиа-сессия для уведомления, шторки и экрана блокировки. */
    @OptIn(UnstableApi::class)
    fun mediaSession(context: Context): MediaSession = synchronized(this) {
        session ?: run {
            val appContext = context.applicationContext
            val openIntent = PendingIntent.getActivity(
                appContext,
                2,
                Intent(appContext, MainActivity::class.java).apply {
                    flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
                },
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
            val stopButton = CommandButton.Builder(CommandButton.ICON_STOP)
                .setPlayerCommand(Player.COMMAND_STOP)
                .setDisplayName(appContext.getString(R.string.player_stop_action))
                .setSlots(CommandButton.SLOT_BACK)
                .build()
            val callback = object : MediaSession.Callback {
                override fun onPlayerInteractionFinished(
                    session: MediaSession,
                    controllerInfo: MediaSession.ControllerInfo,
                    playerCommands: Player.Commands,
                ) {
                    if (playerCommands.containsAny(Player.COMMAND_STOP)) {
                        onStopRequested?.invoke()
                    }
                }
            }
            MediaSession.Builder(appContext, PrivateSessionPlayer(get(appContext), appContext.getString(R.string.app_name)))
                .setSessionActivity(openIntent)
                .setCallback(callback)
                .setMediaButtonPreferences(listOf(stopButton))
                .build()
                .also { session = it }
        }
    }

    fun peek(): ExoPlayer? = instance

    internal fun ownsResumePosition(player: ExoPlayer, uri: String, generation: Long): Boolean = synchronized(this) {
        if (instance !== player || readiness.hasFailed(nextPlayerToken)) return false
        val request = readiness.submittedRequest(nextPlayerToken) ?: return false
        request.uri == uri &&
            request.contentGeneration == generation &&
            runCatching { player.currentMediaItem?.mediaId == request.mediaId }.getOrDefault(false)
    }

    internal fun saveProgress() {
        val player = instance ?: return
        val submitted = _submittedContent.value ?: return
        if (!ownsResumePosition(player, submitted.uri, submitted.contentGeneration)) return
        val selectedUri = MovieSelectionStore.uri.value?.toString()
        val identity = if (submitted.uri == selectedUri &&
            submitted.contentGeneration == MovieSelectionStore.contentGeneration.value
        ) {
            // Same content generation is still selected: use its latest confirmed
            // revision/hash (they can be learned after submit). During a hash
            // revalidation the current hash is null — keep the last confirmed one
            // of this submitted content instead of relabelling it as unknown.
            val previousIdentity = submittedIdentity?.takeIf { it.uri == submitted.uri }
            SubmittedIdentity(
                uri = submitted.uri,
                contentRevision = MovieSelectionStore.contentRevision.value,
                sha256 = MovieSelectionStore.info.value?.sha256 ?: previousIdentity?.sha256,
            )
        } else {
            submittedIdentity ?: return
        }
        val duration = runCatching { player.duration }.getOrDefault(0L)
        if (duration <= 0L || (awaitingResumeHash && identity.sha256 != null)) return
        val position = runCatching { player.currentPosition }.getOrDefault(-1L)
        if (position < 0L) return
        val save = if (position < duration - 5_000L) position else 0L
        SettingsStore.setResumePosition(identity.uri, save, identity.contentRevision, identity.sha256)
    }

    /** Освобождает ExoPlayer и MediaSession; повторный вызов безопасен. */
    fun release() {
        val oldSession: MediaSession?
        val oldPlayer: ExoPlayer?
        synchronized(this) {
            onStopRequested = null
            oldSession = session
            session = null
            oldPlayer = instance
            saveProgress()
            instance = null
            readiness.retirePlayer(nextPlayerToken)
            _submittedContent.value = null
            submittedIdentity = null
            _preparedContent.value = null
            _playbackError.value = false
            _frameGeneration.value += 1
            _playerToken.value = 0L
            _player.value = null
            lastSubmittedStartPositionMs = 0L
            _generation.value += 1
        }
        runCatching { oldSession?.release() }
        runCatching { oldPlayer?.release() }
    }
}
