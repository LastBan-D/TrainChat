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
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import dev.trainchat.R
import dev.trainchat.connect.ConnectionStatus
import dev.trainchat.media.PlaybackController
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
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    LaunchedEffect(player, lifecycle) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            while (isActive) {
                ticker.positionMs.longValue = player.currentPosition.coerceAtLeast(0L)
                ticker.durationMs.longValue = player.duration.takeIf { it > 0 } ?: 0L
                ticker.syncErrorMs.value = if (state.connection.isHost) {
                    null
                } else {
                    state.sync.errorMsFor(ticker.positionMs.longValue)
                }
                delay(500)
            }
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
    val uri by state.selectedUri.collectAsState()
    val movieName by state.selectedName.collectAsState()
    val unread by state.chat.unread.collectAsState()
    val frameGeneration by PlaybackController.frameGeneration.collectAsState()
    val playerToken by PlaybackController.playerToken.collectAsState()
    val playbackFailed by PlaybackController.playbackError.collectAsState()
    val peer by state.connection.peer.collectAsState()
    val connectionStatus by state.connection.status.collectAsState()
    val participants by state.connection.participants.collectAsState()
    val localMedia by state.selectedMedia.collectAsState()
    val mediaCompatibility = dev.trainchat.proto.mediaCompatibility(localMedia, peer?.media)
    val mediaMismatch = mediaCompatibility == dev.trainchat.proto.MediaCompatibility.Mismatch
    // Any missing side or incomplete metadata means synchronization is not
    // allowed; do not claim «In sync» just because one side is still null.
    val mediaInsufficient = mediaCompatibility == dev.trainchat.proto.MediaCompatibility.InsufficientMetadata
    val mismatchLabel = mismatchLabel(mediaMismatch, peer?.media?.name)

    var menuVisible by remember { mutableStateOf(false) }
    var playerError by remember { mutableStateOf<String?>(null) }
    // Строки читаем в composable: `context.getString` внутри `remember`
    // и колбэков плеера не учитывает смену конфигурации
    // (LocalContextGetResourceValueCall).
    val playerFileErrorText = stringResource(R.string.player_error_file)
    LaunchedEffect(playbackFailed) {
        playerError = if (playbackFailed) playerFileErrorText else null
    }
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

    var controlInteraction by remember { mutableIntStateOf(0) }
    AutoHideControls(isPlaying, controlsVisible, menuVisible, controlInteraction) { controlsVisible = false }

    PlayerWindowEffects(player, fullscreen, isPlaying, state.keepScreenOn, onFullscreenChange)

    val handleBack = {
        when {
            fullscreen -> fullscreen = false
            connectionStatus != ConnectionStatus.Idle && chatState != ChatDockState.Hidden -> chatState = ChatDockState.Hidden
            else -> onBack()
        }
    }
    BackHandler(onBack = handleBack)

    PlaybackSyncBridge(player, playbackTicker) { playerError = playerFileErrorText }

    val inRoom = connectionStatus != ConnectionStatus.Idle
    val onChatClicked = rememberChatToggle(inRoom, connectionStatus, chatState) { chatState = it }

    BoxWithConstraints(Modifier.fillMaxSize().background(Color.Black)) {
        val landscape = maxWidth > maxHeight
        val videoPanel: @Composable (Modifier) -> Unit = { videoModifier ->
            if (controlsVisible) {
                PlayerTopBar(
                    title = movieName ?: stringResource(R.string.player_default_title),
                    status = connectionStatus,
                    participantCount = if (participants.size > 2) participants.size else 0,
                    syncError = playbackTicker.syncErrorMs,
                    mediaMismatch = mediaMismatch,
                    mediaInsufficient = mediaInsufficient,
                    isHost = state.connection.isHost,
                    onBack = handleBack,
                    onMenu = {
                        controlsVisible = true
                        menuVisible = true
                    },
                    onChat = onChatClicked,
                    unread = unread,
                    menuContent = {
                        if (menuVisible) {
                            PlayerMenu(
                                fullscreen,
                                dismiss = { menuVisible = false },
                                toggleFullscreen = {
                                    fullscreen = !fullscreen
                                    controlsVisible = true
                                },
                                onOpenSettings,
                                onOpenDiagnostics,
                                onOpenLibrary,
                            )
                        }
                    },
                )
            }
            VideoArea(
                player = player,
                playerToken = playerToken,
                frameGeneration = frameGeneration,
                uri = uri,
                mismatchLabel = mismatchLabel,
                playerError = playerError,
                ticker = playbackTicker,
                controlsVisible = controlsVisible,
                onTap = { controlsVisible = !controlsVisible },
                onScrub = { controlInteraction++ },
                onTogglePlay = {
                    controlInteraction++
                    controlsVisible = true
                    togglePlayback(player)
                },
                onSeek = {
                    controlInteraction++
                    controlsVisible = true
                    player.seekTo(it)
                },
                onOpenLibrary = onOpenLibrary,
                onRetryError = {
                    playerError = null
                    if (!PlaybackController.retry(player)) player.prepare()
                    player.play()
                },
                landscape = landscape || fullscreen,
                modifier = videoModifier,
            )
        }
        val chatPanel: @Composable (Modifier) -> Unit = { chatModifier ->
            PlayerChatPanel(state, unread, chatState, connectionStatus, { chatState = it }, onOpenChat, chatModifier)
        }
        PlayerLayout(landscape, inRoom, chatState, videoPanel, chatPanel)
    }
}

@Composable
private fun PlayerMenu(
    fullscreen: Boolean,
    dismiss: () -> Unit,
    toggleFullscreen: () -> Unit,
    onOpenSettings: () -> Unit,
    onOpenDiagnostics: () -> Unit,
    onOpenLibrary: () -> Unit,
) {
    DropdownMenu(
        expanded = true,
        onDismissRequest = { dismiss() },
    ) {
        DropdownMenuItem(
            text = {
                Text(
                    stringResource(
                        if (fullscreen) R.string.player_menu_exit_fullscreen else R.string.player_menu_fullscreen,
                    ),
                )
            },
            onClick = {
                dismiss()
                toggleFullscreen()
            },
        )
        DropdownMenuItem(
            text = { Text(stringResource(R.string.player_menu_settings)) },
            onClick = {
                dismiss()
                onOpenSettings()
            },
        )
        DropdownMenuItem(
            text = { Text(stringResource(R.string.common_diagnostics)) },
            onClick = {
                dismiss()
                onOpenDiagnostics()
            },
        )
        DropdownMenuItem(
            text = { Text(stringResource(R.string.common_open_library)) },
            onClick = {
                dismiss()
                onOpenLibrary()
            },
        )
    }
}

@Composable
private fun PlayerLayout(
    landscape: Boolean,
    inRoom: Boolean,
    chatState: ChatDockState,
    videoPanel: @Composable (Modifier) -> Unit,
    chatPanel: @Composable (Modifier) -> Unit,
) {
    if (landscape) {
        Row(modifier = Modifier.fillMaxSize().imePadding()) {
            Column(modifier = Modifier.weight(1f).fillMaxHeight()) {
                videoPanel(Modifier.weight(1f))
            }
            if (inRoom && chatState != ChatDockState.Hidden) {
                chatPanel(Modifier.width(340.dp).fillMaxHeight())
            }
        }
    } else {
        BoxWithConstraints(modifier = Modifier.fillMaxSize().imePadding()) {
            val chatHeight = when (chatState) {
                ChatDockState.Hidden -> 32.dp + 44.dp * LocalDensity.current.fontScale
                ChatDockState.Peek -> 160.dp
                ChatDockState.Half -> maxHeight * 0.45f
                ChatDockState.Full -> maxHeight * 0.82f
            }
            Column(modifier = Modifier.fillMaxSize()) {
                videoPanel(Modifier.fillMaxWidth().weight(1f))
                val animatedChatHeight by animateDpAsState(chatHeight, label = "chat-height")
                if (inRoom) {
                    chatPanel(Modifier.fillMaxWidth().height(animatedChatHeight))
                }
            }
        }
    }
}

@OptIn(UnstableApi::class)
@Composable
private fun PlayerWindowEffects(
    player: ExoPlayer,
    fullscreen: Boolean,
    isPlaying: Boolean,
    keepAwake: Boolean,
    onFullscreenChange: (Boolean) -> Unit,
) {
    val context = LocalContext.current
    val view = LocalView.current
    val activity = context as? android.app.Activity
    LaunchedEffect(fullscreen) { onFullscreenChange(fullscreen) }
    DisposableEffect(Unit) {
        onDispose { onFullscreenChange(false) }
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
    DisposableEffect(isPlaying) {
        view.keepScreenOn = isPlaying && keepAwake
        onDispose { view.keepScreenOn = false }
    }

    // Глобальная «пауза в фоне» перенесена в appGraph/BackgroundPauseController
    // и слушает ProcessLifecycleOwner, а не lifecycle экрана PlayerScreen.

    // Тик позиции живёт в rememberPlaybackTicker(player) выше: корень
    // не читает позицию, чтобы бегущие секунды не инвалидировали весь экран.

    // Медиа-элемент и подготовку привязывает app-lifetime MediaPreparationCoordinator:
    // смена фильма в Chat/Library или через SystemUI не зависит от видимости Player.

    DisposableEffect(player) {
        onDispose {
            if (PlaybackController.peek() === player && !player.isReleased) PlaybackController.saveProgress()
        }
    }
}

@Composable
private fun PlayerChatPanel(
    state: PlayerStateHolder,
    unread: Int,
    chatState: ChatDockState,
    connectionStatus: ConnectionStatus,
    onStateChange: (ChatDockState) -> Unit,
    onOpenChat: () -> Unit,
    modifier: Modifier,
) {
    val historyVisible = canShowChatHistory(state.chat.repository, state.chat.lastPayload)
    val storedMessages by state.chat.messages.collectAsState()
    val messages = if (historyVisible) storedMessages else emptyList()
    ChatDock(
        messages = messages,
        unread = unread,
        state = chatState,
        connected = historyVisible && connectionStatus == ConnectionStatus.Connected,
        onStateChange = onStateChange,
        onOpenFull = onOpenChat,
        repository = state.chat.repository,
        modifier = modifier,
    )
}

private fun nextChatState(inRoom: Boolean, connectionStatus: ConnectionStatus, chatState: ChatDockState): ChatDockState = when {
    !inRoom -> ChatDockState.Hidden
    connectionStatus != ConnectionStatus.Connected &&
        chatState == ChatDockState.Hidden -> ChatDockState.Half
    chatState == ChatDockState.Full -> ChatDockState.Hidden
    else -> chatState.step(expand = true)
}

@Composable
private fun mismatchLabel(mediaMismatch: Boolean, peerName: String?): String? = if (mediaMismatch) {
    val namedPeer = peerName?.takeIf { it.isNotBlank() }
    if (namedPeer != null) {
        stringResource(R.string.player_mismatch_peer, namedPeer)
    } else {
        stringResource(R.string.player_mismatch_generic)
    }
} else {
    null
}

@Composable
private fun rememberChatToggle(
    inRoom: Boolean,
    connectionStatus: ConnectionStatus,
    chatState: ChatDockState,
    change: (ChatDockState) -> Unit,
): () -> Unit {
    // Новая комната открывается в том же составе экрана: не показываем
    // панель в состоянии, оставшемся от прошлой комнаты. Сброс — только на
    // переходе «были в комнате → вышли», чтобы не затирать восстановленный
    // chat dock после process death, пока сессия ещё восстанавливается.
    var wasInRoom by remember { mutableStateOf(inRoom) }
    LaunchedEffect(inRoom) {
        if (wasInRoom && !inRoom) change(ChatDockState.Peek)
        wasInRoom = inRoom
    }
    // Без связи панель всё равно открывается: внутри неё видно «Нет связи»,
    // иначе нажатие на конверт молча ничего не делало.
    // Лямбда запоминается по ключам: переданная «голой» она создавалась бы
    // заново при каждой рекомпозиции корня, и дочерние композаблы не смогли
    // бы пропустить обновление (см. M5 — стабильность колбэков).
    return remember(inRoom, connectionStatus, chatState) {
        {
            change(nextChatState(inRoom, connectionStatus, chatState))
        }
    }
}

@OptIn(UnstableApi::class)
private fun togglePlayback(player: ExoPlayer) {
    if (player.isPlaying || (player.playWhenReady && player.playbackState != Player.STATE_ENDED)) {
        player.pause()
    } else {
        player.play()
    }
}

@Composable
private fun AutoHideControls(
    isPlaying: Boolean,
    controlsVisible: Boolean,
    menuVisible: Boolean,
    controlInteraction: Int,
    hide: () -> Unit,
) {
    LaunchedEffect(isPlaying, controlsVisible, menuVisible, controlInteraction) {
        if (controlsVisible && isPlaying && !menuVisible) {
            delay(3500)
            hide()
        }
    }
}
