package dev.trainchat.ui.screens

import androidx.activity.compose.BackHandler
import androidx.annotation.OptIn
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import dev.trainchat.R
import dev.trainchat.connect.ConnectionStatus
import dev.trainchat.service.PlaybackService
import dev.trainchat.ui.player.PlaybackSyncBridge
import dev.trainchat.ui.player.PlaybackTicker
import dev.trainchat.ui.player.PlayerTopBar
import dev.trainchat.ui.player.VideoArea
import dev.trainchat.ui.state.PlayerStateHolder
import dev.trainchat.ui.util.canShowChatHistory
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive

@Composable
private fun rememberPlaybackTicker(player: ExoPlayer, state: PlayerStateHolder): PlaybackTicker {
    val ticker = remember { PlaybackTicker() }
    LaunchedEffect(player) {
        while (isActive) {
            ticker.positionMs.value = player.currentPosition.coerceAtLeast(0L)
            ticker.durationMs.value = player.duration.takeIf { it > 0 } ?: 0L
            ticker.syncErrorMs.value = if (state.connection.isHost) {
                null
            } else {
                state.sync.errorMsFor(ticker.positionMs.value)
            }
            delay(500)
        }
    }
    return ticker
}

@OptIn(UnstableApi::class)
@Composable
fun PlayerScreen(
    onBack: () -> Unit,
    onOpenChat: () -> Unit,
    onOpenSettings: () -> Unit,
    onOpenDiagnostics: () -> Unit,
    onOpenLibrary: () -> Unit,
    onFullscreenChange: (Boolean) -> Unit,
    state: PlayerStateHolder,
) {
    val context = LocalContext.current
    val view = LocalView.current
    val uri by state.selectedUri.collectAsState()
    val movieName by state.selectedName.collectAsState()
    val unread by state.chat.unread.collectAsState()
    val contentGeneration by state.contentGeneration.collectAsState()
    val historyVisible = canShowChatHistory(state.chat.repository)
    val storedMessages by state.chat.messages.collectAsState()
    val messages = if (historyVisible) storedMessages else emptyList()
    val peer by state.connection.peer.collectAsState()
    val connectionStatus by state.connection.status.collectAsState()
    val participants by state.connection.participants.collectAsState()
    val localMedia by state.selectedMedia.collectAsState()
    val mediaCompatibility = dev.trainchat.proto.mediaCompatibility(localMedia, peer?.media)
    val mediaMismatch = when (mediaCompatibility) {
        dev.trainchat.proto.MediaCompatibility.Mismatch -> true
        dev.trainchat.proto.MediaCompatibility.InsufficientMetadata -> localMedia != null && peer?.media != null
        dev.trainchat.proto.MediaCompatibility.Match -> false
    }
    val mismatchLabel = if (mediaMismatch) {
        val namedPeer = peer?.media?.name?.takeIf { it.isNotBlank() }
        if (namedPeer != null) {
            stringResource(R.string.player_mismatch_peer, namedPeer)
        } else {
            stringResource(R.string.player_mismatch_generic)
        }
    } else {
        null
    }

    var menuVisible by remember { mutableStateOf(false) }
    var playerError by remember { mutableStateOf<String?>(null) }
    // Строки читаем в composable: `context.getString` внутри `remember`
    // и колбэков плеера не учитывает смену конфигурации
    // (LocalContextGetResourceValueCall).
    val playerFileErrorText = stringResource(R.string.player_error_file)
    var chatState by rememberSaveable { mutableStateOf(ChatDockState.Peek) }
    var controlsVisible by rememberSaveable { mutableStateOf(true) }
    var fullscreen by rememberSaveable { mutableStateOf(false) }
    // После явного stop сервис освобождает плеер и увеличивает generation:
    // экран пересоздаёт ExoPlayer и заново готовит выбранный фильм.
    val playerGeneration by state.playerGeneration.collectAsState()
    val player = remember(playerGeneration) { state.player(context) }
    // Уведомление и foreground-режим mediaPlayback живут в PlaybackService,
    // а не в композиции экрана: переход в чат/настройки их не снимает.
    LaunchedEffect(player) { PlaybackService.start(context) }
    // Тик позиции изолирован в holder: корень не читает бегущие секунды,
    // иначе весь экран (включая чат) пересобирался бы каждые 500 мс.
    val playbackTicker = rememberPlaybackTicker(player, state)
    val isPlaying by playbackTicker.isPlaying
    val sync = state.sync
    val activity = context as? android.app.Activity

    LaunchedEffect(isPlaying, controlsVisible, menuVisible) {
        if (controlsVisible && isPlaying && !menuVisible) {
            delay(3500)
            controlsVisible = false
        }
    }

    LaunchedEffect(fullscreen) { onFullscreenChange(fullscreen) }
    DisposableEffect(Unit) {
        onDispose { onFullscreenChange(false) }
    }

    BackHandler {
        when {
            fullscreen -> fullscreen = false
            connectionStatus != ConnectionStatus.Idle && chatState != ChatDockState.Hidden -> chatState = ChatDockState.Hidden
            else -> onBack()
        }
    }

    DisposableEffect(fullscreen) {
        val controller = activity?.window?.let {
            androidx.core.view.WindowCompat.getInsetsController(it, view)
        }
        if (fullscreen) {
            controller?.systemBarsBehavior =
                androidx.core.view.WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            controller?.hide(androidx.core.view.WindowInsetsCompat.Type.systemBars())
        } else {
            controller?.show(androidx.core.view.WindowInsetsCompat.Type.systemBars())
        }
        onDispose {
            controller?.show(androidx.core.view.WindowInsetsCompat.Type.systemBars())
        }
    }

    PlaybackSyncBridge(player, playbackTicker) { playerError = playerFileErrorText }

    DisposableEffect(isPlaying) {
        view.keepScreenOn = isPlaying && state.keepScreenOn
        onDispose { view.keepScreenOn = false }
    }

    // Глобальная «пауза в фоне» перенесена в AppGraph/BackgroundPauseController
    // и слушает ProcessLifecycleOwner, а не lifecycle экрана PlayerScreen.

    // Тик позиции живёт в rememberPlaybackTicker(player) выше: корень
    // не читает позицию, чтобы бегущие секунды не инвалидировали весь экран.

    LaunchedEffect(uri, contentGeneration, player) {
        val selected = uri ?: return@LaunchedEffect
        playerError = null
        val uriString = selected.toString()
        val bound = dev.trainchat.media.PlaybackController.isPreparedFor(player, uriString, contentGeneration)
        val freshMedia = !bound || player.currentMediaItem?.localConfiguration?.uri != selected
        if (freshMedia) {
            val title = state.selectedName.value?.takeIf { it.isNotBlank() }
            player.setMediaItem(
                MediaItem.Builder()
                    .setUri(selected)
                    .setMediaMetadata(MediaMetadata.Builder().setTitle(title).build())
                    .build(),
            )
            player.prepare()
            dev.trainchat.media.PlaybackController.markPrepared(player, uriString, contentGeneration)
        }
        state.markPlayed(selected)

        // Продолжаем с места только в одиночном просмотре: в комнате
        // позицией управляет хост.
        if (connectionStatus != ConnectionStatus.Connected && player.currentPosition < 2_000L) {
            val saved = state.resumePosition(selected.toString())
            val duration = player.duration
            if (saved > 5_000L && (duration <= 0 || saved < duration - 5_000L)) {
                player.seekTo(saved)
            }
        }
    }

    DisposableEffect(uri, player) {
        onDispose {
            val selected = uri ?: return@onDispose
            if (player.isReleased) return@onDispose
            val duration = player.duration
            val position = player.currentPosition
            val save = if (duration > 0 && position < duration - 5_000L) position else 0L
            state.saveResumePosition(selected.toString(), save)
        }
    }

    LaunchedEffect(sync, player) {
        sync.remoteAnchor.collect { anchor ->
            if (anchor != null) state.applyRemoteState(player)
        }
    }

    val inRoom = connectionStatus != ConnectionStatus.Idle
    // Новая комната открывается в том же составе экрана: не показываем
    // панель в состоянии, оставшемся от прошлой комнаты. Сброс — только на
    // переходе «были в комнате → вышли», чтобы не затирать восстановленный
    // chat dock после process death, пока сессия ещё восстанавливается.
    var wasInRoom by remember { mutableStateOf(inRoom) }
    LaunchedEffect(inRoom) {
        if (wasInRoom && !inRoom) chatState = ChatDockState.Peek
        wasInRoom = inRoom
    }
    // Без связи панель всё равно открывается: внутри неё видно «Нет связи»,
    // иначе нажатие на конверт молча ничего не делало.
    // Лямбда запоминается по ключам: переданная «голой» она создавалась бы
    // заново при каждой рекомпозиции корня, и дочерние композаблы не смогли
    // бы пропустить обновление (см. M5 — стабильность колбэков).
    val onChatClicked: () -> Unit = remember(inRoom, connectionStatus, chatState) {
        {
            chatState = when {
                !inRoom -> ChatDockState.Hidden
                connectionStatus != ConnectionStatus.Connected &&
                    chatState == ChatDockState.Hidden -> ChatDockState.Half
                chatState == ChatDockState.Full -> ChatDockState.Hidden
                else -> chatState.step(expand = true)
            }
        }
    }

    BoxWithConstraints(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black),
    ) {
        val landscape = maxWidth > maxHeight
        val chatHeight = when (chatState) {
            ChatDockState.Hidden -> 64.dp
            ChatDockState.Peek -> 160.dp
            ChatDockState.Half -> maxHeight * 0.45f
            ChatDockState.Full -> maxHeight * 0.82f
        }

        val videoPanel: @Composable (Modifier) -> Unit = { videoModifier ->
            if (controlsVisible) {
                PlayerTopBar(
                    title = movieName ?: stringResource(R.string.player_default_title),
                    status = connectionStatus,
                    participantCount = if (participants.size > 2) participants.size else 0,
                    syncError = playbackTicker.syncErrorMs,
                    mediaMismatch = mediaMismatch,
                    isHost = state.connection.isHost,
                    onBack = onBack,
                    onMenu = {
                        controlsVisible = true
                        menuVisible = true
                    },
                    onChat = onChatClicked,
                    unread = unread,
                    menuContent = {
                        if (menuVisible) {
                            DropdownMenu(
                                expanded = true,
                                onDismissRequest = { menuVisible = false },
                            ) {
                                DropdownMenuItem(
                                    text = { Text(if (fullscreen) stringResource(R.string.player_menu_exit_fullscreen) else stringResource(R.string.player_menu_fullscreen)) },
                                    onClick = {
                                        menuVisible = false
                                        fullscreen = !fullscreen
                                        controlsVisible = true
                                    },
                                )
                                DropdownMenuItem(
                                    text = { Text(stringResource(R.string.player_menu_settings)) },
                                    onClick = {
                                        menuVisible = false
                                        onOpenSettings()
                                    },
                                )
                                DropdownMenuItem(
                                    text = { Text(stringResource(R.string.common_diagnostics)) },
                                    onClick = {
                                        menuVisible = false
                                        onOpenDiagnostics()
                                    },
                                )
                                DropdownMenuItem(
                                    text = { Text(stringResource(R.string.common_open_library)) },
                                    onClick = {
                                        menuVisible = false
                                        onOpenLibrary()
                                    },
                                )
                            }
                        }
                    },
                )
            }
            VideoArea(
                player = player,
                playerGeneration = playerGeneration.toLong(),
                uri = uri,
                mismatchLabel = mismatchLabel,
                playerError = playerError,
                ticker = playbackTicker,
                controlsVisible = controlsVisible,
                onTap = { controlsVisible = !controlsVisible },
                onTogglePlay = {
                    controlsVisible = true
                    if (player.isPlaying || (player.playWhenReady && player.playbackState != Player.STATE_ENDED)) player.pause() else player.play()
                },
                onSeek = {
                    controlsVisible = true
                    player.seekTo(it)
                },
                onOpenLibrary = onOpenLibrary,
                onRetryError = {
                    playerError = null
                    player.prepare()
                    player.play()
                },
                landscape = true,
                modifier = videoModifier,
            )
        }
        val chatPanel: @Composable (Modifier) -> Unit = { chatModifier ->
            ChatDock(
                messages = messages,
                unread = unread,
                state = chatState,
                connected = historyVisible && connectionStatus == ConnectionStatus.Connected,
                onStateChange = { chatState = it },
                onOpenFull = onOpenChat,
                repository = state.chat.repository,
                modifier = chatModifier,
            )
        }
        if (landscape) {
            Row(modifier = Modifier.fillMaxSize()) {
                Column(modifier = Modifier.weight(1f).fillMaxHeight()) {
                    videoPanel(Modifier.weight(1f))
                }
                if (inRoom && chatState != ChatDockState.Hidden) {
                    chatPanel(Modifier.width(340.dp).fillMaxHeight())
                }
            }
        } else {
            Column(modifier = Modifier.fillMaxSize()) {
                videoPanel(Modifier.fillMaxWidth().weight(1f))
                val animatedChatHeight by animateDpAsState(chatHeight, label = "chat-height")
                if (inRoom) {
                    chatPanel(Modifier.fillMaxWidth().height(animatedChatHeight).imePadding())
                }
            }
        }
    }
}
