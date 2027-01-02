package dev.trainchat.di

import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import dev.trainchat.connect.ConnectionManager
import dev.trainchat.connect.ConnectionStatus
import dev.trainchat.data.SettingsStore
import dev.trainchat.diag.DiagnosticsLog
import dev.trainchat.media.MovieSelectionStore
import dev.trainchat.media.PlaybackController
import dev.trainchat.media.RemoteControlGuard
import dev.trainchat.proto.MediaInfo
import dev.trainchat.proto.PlaybackAction
import dev.trainchat.proto.mediaSyncAllowed
import dev.trainchat.sync.MAX_POSITION_MS
import dev.trainchat.sync.SPEED_CORRECTION_MS
import dev.trainchat.sync.SyncEngine
import dev.trainchat.util.bestEffort
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

internal class SyncCoordinator(
    private val scope: CoroutineScope,
    private val connection: ConnectionManager,
    private val sync: SyncEngine,
) {
    @Volatile
    private var activePlayer: ExoPlayer? = null

    @Volatile
    private var lastSyncAllowed: Boolean? = null

    private fun preparedForCurrent(player: ExoPlayer): Boolean = PlaybackController.isPreparedFor(
        player,
        MovieSelectionStore.uri.value?.toString(),
        MovieSelectionStore.contentGeneration.value,
    )

    private fun mediaAllowed(peerId: String? = null, player: ExoPlayer? = PlaybackController.peek()): Boolean {
        val prepared = player != null && preparedForCurrent(player)
        val local = MovieSelectionStore.info.value
        if (connection.isHost && peerId == null) return prepared && connection.hasCompatibleGuest(local)
        val remote = if (connection.isHost) {
            peerId?.let(connection::mediaForPeer)
        } else {
            connection.peer.value?.media
        }
        return syncMediaAllowed(
            isPrepared = prepared,
            local = local,
            remote = remote,
        )
    }

    private var speedReset: Job? = null
    private var speedResetPlayer: ExoPlayer? = null

    private fun restoreNormalSpeed(player: ExoPlayer?) {
        speedReset?.cancel()
        speedReset = null
        speedResetPlayer = null
        if (player == null || connection.isHost) return
        if (player.playbackParameters.speed != 1f) player.setPlaybackSpeed(1f)
    }

    private fun onMediaContextChanged() {
        sync.invalidateRemoteAnchor()
        restoreNormalSpeed(PlaybackController.peek())
    }

    // Ошибка единичной команды плеера сохраняет наблюдение за последующими командами.
    @Suppress("TooGenericExceptionCaught")
    fun start() {
        scope.launch {
            MovieSelectionStore.info.collect {
                val allowed = mediaAllowed()
                if (lastSyncAllowed != allowed || !allowed) onMediaContextChanged()
                lastSyncAllowed = allowed
            }
        }
        scope.launch {
            connection.peer.collect {
                val allowed = mediaAllowed()
                if (lastSyncAllowed != allowed || !allowed) onMediaContextChanged()
                lastSyncAllowed = allowed
            }
        }
        scope.launch { MovieSelectionStore.uri.collect { onMediaContextChanged() } }
        scope.launch { MovieSelectionStore.contentRevision.collect { onMediaContextChanged() } }
        scope.launch { MovieSelectionStore.contentGeneration.collect { onMediaContextChanged() } }
        observePreparedContent()
        observeAnchorRequests()
        observeRemoteAnchor()
        // Позднее подключение: пока не пришёл первый Pong, смещение часов
        // неизвестно и якорь идущего хоста не превращается в позицию. Сразу
        // пересчитываем после первого Pong, не дожидаясь следующего якоря —
        // иначе при экономии энергии гость до 8 с играет с начала. Держим
        // это на уровне приложения, а не в экране плеера: воспроизведение
        // могли запустить из шторки или другого экрана.
        scope.launch {
            sync.pongCount.collect {
                PlaybackController.peek()?.let { player ->
                    if (player.currentMediaItem != null) applyRemoteState(player)
                }
            }
        }
        startSyncLoop()
        // Don't keep a released ExoPlayer (and its listener graph) reachable
        // from the app-scope coordinator after SystemUI/notification stopped it.
        scope.launch {
            PlaybackController.player.collect { player ->
                activePlayer = resolveActivePlayer(activePlayer, player)
            }
        }

        // Команды гостя: хост применяет у себя и сразу шлёт авторитетный якорь.
        scope.launch {
            sync.commands.collect { command ->
                val player = PlaybackController.peek() ?: return@collect
                val allowed = connection.isHost && command.senderId?.let { mediaAllowed(it, player) } == true
                if (!allowed) {
                    sync.invalidateRemoteAnchor()
                    restoreNormalSpeed(player)
                    return@collect
                }
                val duration = runCatching { player.duration }.getOrDefault(0L)
                val maxPosition = maxSyncPosition(duration)
                val safePosition = clampSyncCommandPosition(command.positionMs, maxPosition)
                RemoteControlGuard.markRemoteChange(
                    safePosition,
                    kind = if (command.action == PlaybackAction.SEEK) {
                        RemoteControlGuard.Kind.SEEK
                    } else {
                        RemoteControlGuard.Kind.PLAY_STATE
                    },
                )

                val applied = applyRemoteCommand(command.action) {
                    when (command.action) {
                        PlaybackAction.PLAY -> player.play()
                        PlaybackAction.PAUSE -> player.pause()
                        PlaybackAction.SEEK -> player.seekTo(safePosition)
                    }
                }
                if (!applied) return@collect

                if (command.action == PlaybackAction.SEEK) {
                    DiagnosticsLog.add("хост: команда SEEK → $safePosition мс")
                }

                bestEffort {
                    sync.publish(
                        // Publish the clamped position actually held by the player;
                        // SEEK is clamped to the known duration above. Right after
                        // player.seekTo() currentPosition may still be the old
                        // masking position, so SEEK publishes the verified target.
                        positionMs = publishedSyncPosition(
                            action = command.action,
                            safePosition = safePosition,
                            currentPositionMs = player.currentPosition,
                            maxPositionMs = maxPosition,
                        ),
                        playing = playbackIntent(player),
                        appliedCommand = command,
                    )
                }
            }
        }
    }

    /**
     * Единая точка применения якоря гостем: вызывается и из плеера (сразу
     * при получении якоря), и из фонового цикла. Обе ветки используют одну
     * логику, поэтому повторной/противоречивой перемотки не возникает.
     */
    suspend fun applyRemoteState(player: ExoPlayer) {
        if (activePlayer !== player) {
            val changed = activePlayer != null
            activePlayer = player
            if (changed) sync.invalidateRemoteAnchor()
        }
        if (!mediaAllowed(player = player)) {
            sync.invalidateRemoteAnchor()
            restoreNormalSpeed(player)
            return
        }
        if (connection.isHost || sync.backgroundPaused || !sync.anchorIsFresh()) return
        val anchor = sync.remoteAnchor.value ?: return

        bestEffort {
            // При буферизации состояние кадров не отражает намерение играть.
            // Пауза хоста должна действовать до завершения буферизации у гостя.
            if (anchor.playing != player.playWhenReady) {
                RemoteControlGuard.markRemoteChange(
                    player.currentPosition,
                    kind = RemoteControlGuard.Kind.PLAY_STATE,
                )
                player.playWhenReady = anchor.playing
            }

            applyPositionCorrection(player)
        }
    }

    internal fun applyPositionCorrection(player: ExoPlayer) {
        when (val correction = sync.correctionFor(player.currentPosition)) {
            null -> {
                // SyncEngine already applied the active dead zone, including power saving.
                // Keep the current correction while the host clock is still unknown.
                if (sync.errorMsFor(player.currentPosition) != null) restoreNormalSpeed(player)
            }

            else -> correction.seekToMs?.let { target ->
                // Якорь, из которого посчитан target, уже отыгран —
                // пока не придёт следующий, повторно не корректируем.
                val duration = player.duration
                val safeTarget = if (duration > 0) {
                    target.coerceIn(0L, duration)
                } else {
                    target.coerceIn(0L, MAX_POSITION_MS)
                }
                sync.consumeRemoteAnchor()
                RemoteControlGuard.markRemoteChange(safeTarget, kind = RemoteControlGuard.Kind.SEEK)
                DiagnosticsLog.add("гость: подгонка позиции → $safeTarget мс")
                player.seekTo(safeTarget)
                restoreNormalSpeed(player)
            } ?: correction.speed?.let { speed ->
                // Скорость не порождает событий play/pause/seek — эха не будет.
                val rate = speed.toFloat()
                if (player.playbackParameters.speed != rate) player.setPlaybackSpeed(rate)
                // Periodic anchors may refine the rate but must not keep pushing
                // the end of this correction window forward.
                if (speedReset?.isActive != true || speedResetPlayer !== player) {
                    speedReset?.cancel()
                    speedResetPlayer = player
                    speedReset = scope.launch {
                        delay(SPEED_CORRECTION_MS)
                        if (PlaybackController.peek() === player) {
                            player.setPlaybackSpeed(1f)
                        }
                        speedResetPlayer = null
                    }
                }
            }
        }
    }

    /**
     * Периодическая синхронизация на уровне приложения: продолжает работать,
     * когда хост или гость ушли из плеера в чат.
     */
    private fun observePreparedContent() {
        scope.launch {
            PlaybackController.preparedContent.collect { prepared ->
                onMediaContextChanged()
                if (prepared != null &&
                    connection.isHost &&
                    connection.status.value == ConnectionStatus.Connected
                ) {
                    val player = PlaybackController.peek()
                    if (player != null && mediaAllowed(player = player)) {
                        bestEffort {
                            sync.publish(
                                positionMs = player.currentPosition.coerceIn(0L, MAX_POSITION_MS),
                                playing = playbackIntent(player),
                            )
                        }
                    }
                }
            }
        }
    }

    private fun observeAnchorRequests() {
        // A guest that has just prepared its current item asks the host for a fresh
        // anchor so remote application resumes without waiting for the next cadence.
        scope.launch {
            connection.anchorRequests.collect {
                if (!connection.isHost || connection.status.value != ConnectionStatus.Connected) {
                    return@collect
                }
                val player = PlaybackController.peek() ?: return@collect
                if (!mediaAllowed(player = player)) return@collect
                bestEffort {
                    sync.publish(
                        positionMs = player.currentPosition.coerceIn(0L, MAX_POSITION_MS),
                        playing = playbackIntent(player),
                    )
                }
            }
        }
    }

    private fun observeRemoteAnchor() {
        // Apply a fresh anchor immediately even when Player is not the visible screen.
        scope.launch {
            sync.remoteAnchor.collect { anchor ->
                if (anchor == null) return@collect
                val player = PlaybackController.peek() ?: return@collect
                applyRemoteState(player)
            }
        }
    }

    private fun startSyncLoop() {
        scope.launch {
            while (true) {
                // Пока комнаты нет — вообще не просыпаемся.
                connection.status.first { it == ConnectionStatus.Connected }

                while (connection.status.value == ConnectionStatus.Connected) {
                    val player = PlaybackController.peek()
                    sync.setPlaybackActive(playbackIntent(player))

                    if (player == null || player.currentMediaItem == null) {
                        // Без фильма синхронизировать нечего; не будим устройство
                        // каждые 2 с — плеер сам сообщит, когда начнёт играть.
                        delay(10_000L)
                        continue
                    }

                    if (connection.isHost) {
                        if (mediaAllowed(player = player)) {
                            bestEffort {
                                sync.publish(
                                    positionMs = player.currentPosition.coerceIn(0L, MAX_POSITION_MS),
                                    playing = playbackIntent(player),
                                )
                            }
                        } else {
                            sync.invalidateRemoteAnchor()
                        }
                    } else {
                        applyRemoteState(player)
                    }

                    val saving = SettingsStore.powerSaving
                    delay(
                        when {
                            player.isPlaying && saving -> 8_000L
                            player.isPlaying -> 1_000L
                            // На паузе состояние почти не меняется — можно реже.
                            saving -> 30_000L
                            else -> 5_000L
                        },
                    )
                }
            }
        }
    }
}

/**
 * Намерение играть, а не «кадры прямо сейчас идут»: при буферизации
 * `isPlaying == false`, хотя пользователь паузу не нажимал.
 */
internal fun playbackIntent(player: ExoPlayer?): Boolean = player != null &&
    player.currentMediaItem != null &&
    player.playWhenReady &&
    player.playbackState != Player.STATE_ENDED

/** Upper bound for a remote playback command position for a media duration. */
internal fun maxSyncPosition(durationMs: Long): Long = if (durationMs > 0) durationMs.coerceAtMost(MAX_POSITION_MS) else MAX_POSITION_MS

internal fun clampSyncCommandPosition(positionMs: Long, maxPositionMs: Long): Long = positionMs.coerceIn(0L, maxPositionMs)

/**
 * Position published after applying a guest command. SEEK publishes the target
 * passed to seekTo() instead of a possibly stale player.currentPosition.
 */
internal fun publishedSyncPosition(
    action: PlaybackAction,
    safePosition: Long,
    currentPositionMs: Long,
    maxPositionMs: Long,
): Long = if (action == PlaybackAction.SEEK) {
    safePosition.coerceIn(0L, maxPositionMs)
} else {
    currentPositionMs.coerceIn(0L, maxPositionMs)
}

internal fun syncMediaAllowed(
    isPrepared: Boolean,
    local: MediaInfo?,
    remote: MediaInfo?,
): Boolean = isPrepared && mediaSyncAllowed(local, remote)

/** Drops the tracked active player when it was released or replaced. */
internal fun resolveActivePlayer(current: ExoPlayer?, observed: ExoPlayer?): ExoPlayer? {
    val replaced = current != null && current !== observed
    return if (observed == null || replaced) null else current
}

internal fun applyRemoteCommand(action: PlaybackAction, apply: () -> Unit): Boolean = runCatching(apply).onFailure { error ->
    if (error !is Exception || error is CancellationException) throw error
    RemoteControlGuard.clear()
    DiagnosticsLog.addFailure("хост: команда $action не применена", error)
}.isSuccess

internal class MediaAdvertisement {
    private var advertised = false

    fun next(
        ready: Boolean,
        media: dev.trainchat.proto.MediaInfo?,
        host: Boolean,
        sender: String,
    ): dev.trainchat.proto.MediaUpdate? {
        if (!ready && !advertised) return null
        advertised = ready
        return dev.trainchat.proto.MediaUpdate(
            media = media.takeIf { ready },
            requestAnchor = ready && !host,
            senderId = sender,
        )
    }
}
