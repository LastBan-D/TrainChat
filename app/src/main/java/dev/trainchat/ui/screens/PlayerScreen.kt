package dev.trainchat.ui.screens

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
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import dev.trainchat.R
import dev.trainchat.connect.ConnectionStatus
import dev.trainchat.data.SettingsStore
import dev.trainchat.di.AppGraph
import dev.trainchat.diag.DiagnosticsLog
import dev.trainchat.media.MediaLibraryStore
import dev.trainchat.media.MovieLibrary
import dev.trainchat.media.PlaybackController
import dev.trainchat.media.RemoteControlGuard
import dev.trainchat.proto.PlaybackAction
import dev.trainchat.ui.player.PlaybackNotification
import dev.trainchat.ui.player.PlaybackTicker
import dev.trainchat.ui.player.PlayerTopBar
import dev.trainchat.ui.player.VideoArea
import dev.trainchat.ui.util.canShowChatHistory
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

@Composable
private fun rememberPlaybackTicker(player: ExoPlayer): PlaybackTicker {
    val ticker = remember { PlaybackTicker() }
    LaunchedEffect(player) {
        while (isActive) {
            ticker.positionMs.value = player.currentPosition.coerceAtLeast(0L)
            ticker.durationMs.value = player.duration.takeIf { it > 0 } ?: 0L
            ticker.syncErrorMs.value = if (AppGraph.connection.isHost) {
                null
            } else {
                AppGraph.sync.errorMsFor(ticker.positionMs.value)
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
) {
    val context = LocalContext.current
    val view = LocalView.current
    val uri by MovieLibrary.uri.collectAsState()
    val movieName by MovieLibrary.name.collectAsState()
    val unread by AppGraph.chat.unread.collectAsState()
    val historyVisible = canShowChatHistory(AppGraph.chat)
    val storedMessages by AppGraph.chat.messages.collectAsState()
    val messages = if (historyVisible) storedMessages else emptyList()
    val peer by AppGraph.connection.peer.collectAsState()
    val connectionStatus by AppGraph.connection.status.collectAsState()
    val participants by AppGraph.connection.participants.collectAsState()
    val localMedia by MovieLibrary.info.collectAsState()
    val mediaMismatch = localMedia != null &&
        peer?.media != null &&
        !localMedia!!.sameAs(peer!!.media!!)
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
    var chatState by remember { mutableStateOf(ChatDockState.Peek) }
    var controlsVisible by remember { mutableStateOf(true) }
    var fullscreen by remember { mutableStateOf(false) }
    val player = remember { PlaybackController.get(context) }
    // Тик позиции изолирован в holder: корень не читает бегущие секунды,
    // иначе весь экран (включая чат) пересобирался бы каждые 500 мс.
    val playbackTicker = rememberPlaybackTicker(player)
    val isPlaying by playbackTicker.isPlaying
    PlaybackNotification(player)
    val sync = AppGraph.sync
    val uiScope = rememberCoroutineScope()
    val activity = context as? android.app.Activity

    LaunchedEffect(isPlaying, controlsVisible) {
        if (controlsVisible && isPlaying) {
            delay(3500)
            controlsVisible = false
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

    // «Играем» — это намерение, а не факт: при буферизации и после seek
    // isPlaying коротко false, и публиковать это как паузу нельзя.
    val playbackIntent = fun(): Boolean = player.currentMediaItem != null &&
        player.playWhenReady &&
        player.playbackState != Player.STATE_ENDED

    val publishState = fun(positionMs: Long, playing: Boolean) {
        uiScope.launch {
            if (AppGraph.connection.isHost &&
                AppGraph.connection.status.value == ConnectionStatus.Connected
            ) {
                try {
                    sync.publish(positionMs, playing)
                } catch (cancelled: kotlinx.coroutines.CancellationException) {
                    throw cancelled
                } catch (_: Throwable) {
                    // нет соединения — следующий тик попробует снова
                }
            }
        }
    }

    val publishImmediately = fun(positionMs: Long) {
        publishState(positionMs, playbackIntent())
    }

    DisposableEffect(player) {
        val listener = object : Player.Listener {
            override fun onIsPlayingChanged(playing: Boolean) {
                playbackTicker.isPlaying.value = playing
                sync.setPlaybackActive(playbackIntent())
                // Буферизация закончилась — сообщаем партнёру актуальное
                // состояние, иначе он останется на паузе из-за ложного якоря.
                if (playing && AppGraph.connection.isHost) {
                    publishImmediately(player.currentPosition)
                }
            }

            override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
                if (AppGraph.connection.isHost) {
                    publishImmediately(player.currentPosition)
                } else if ((
                        reason == Player.PLAY_WHEN_READY_CHANGE_REASON_USER_REQUEST ||
                            reason == Player.PLAY_WHEN_READY_CHANGE_REASON_REMOTE
                        ) &&
                    !sync.backgroundPaused &&
                    !RemoteControlGuard.shouldSuppress(player.currentPosition)
                ) {
                    sync.noteLocalChange()
                    uiScope.launch {
                        try {
                            sync.sendCommand(
                                action = if (playWhenReady) PlaybackAction.PLAY else PlaybackAction.PAUSE,
                                positionMs = player.currentPosition,
                            )
                        } catch (cancelled: kotlinx.coroutines.CancellationException) {
                            throw cancelled
                        } catch (_: Throwable) {
                            // нет связи
                        }
                    }
                }
            }

            override fun onPlayerError(error: PlaybackException) {
                playerError = playerFileErrorText
            }

            override fun onPlaybackStateChanged(playbackState: Int) {
                // Конец фильма: сразу сообщаем паузу, чтобы гости не тянулись
                // за позицией, которая уже вышла за длительность.
                if (playbackState == Player.STATE_ENDED && AppGraph.connection.isHost) {
                    publishState(player.currentPosition, false)
                }
            }

            override fun onPositionDiscontinuity(
                oldPosition: Player.PositionInfo,
                newPosition: Player.PositionInfo,
                reason: Int,
            ) {
                if (reason != SEEK_DISCONTINUITY) return
                if (AppGraph.connection.isHost) {
                    DiagnosticsLog.add("хост: перемотка → ${newPosition.positionMs} мс")
                    publishImmediately(newPosition.positionMs)
                } else if (!RemoteControlGuard.shouldSuppress(newPosition.positionMs)) {
                    sync.noteLocalChange()
                    DiagnosticsLog.add("гость: перемотка → ${newPosition.positionMs} мс")
                    uiScope.launch {
                        try {
                            sync.sendCommand(PlaybackAction.SEEK, newPosition.positionMs)
                        } catch (cancelled: kotlinx.coroutines.CancellationException) {
                            throw cancelled
                        } catch (_: Throwable) {
                            // нет связи
                        }
                    }
                }
            }
        }
        player.addListener(listener)
        playbackTicker.isPlaying.value = player.isPlaying
        playbackTicker.durationMs.value = player.duration.takeIf { it > 0 } ?: 0L
        sync.setPlaybackActive(playbackIntent())
        onDispose { player.removeListener(listener) }
    }

    DisposableEffect(isPlaying) {
        view.keepScreenOn = isPlaying && SettingsStore.keepScreenOnInPlayer
        onDispose { view.keepScreenOn = false }
    }

    val lifecycle = LocalLifecycleOwner.current.lifecycle
    DisposableEffect(lifecycle, player) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_STOP -> {
                    if (SettingsStore.pauseInBackground) {
                        // Ушли в фон/на звонок — ставим на паузу, чтобы не терять
                        // синхронизацию и не тратить батарею без зрителя.
                        // Это локальная пауза: хосту она уходить не должна, и
                        // синхронизация не должна её снимать до возврата в UI.
                        // Флаг ставим и при буферизации: playWhenReady уже true,
                        // и хост своим play() иначе запустил бы звук в кармане.
                        sync.backgroundPaused = true
                        if (player.playWhenReady || player.isPlaying) {
                            RemoteControlGuard.markRemoteChange(player.currentPosition)
                            player.pause()
                        }
                    }
                }

                Lifecycle.Event.ON_START -> sync.backgroundPaused = false
                else -> Unit
            }
        }
        lifecycle.addObserver(observer)
        onDispose { lifecycle.removeObserver(observer) }
    }

    // Тик позиции живёт в rememberPlaybackTicker(player) выше: корень
    // не читает позицию, чтобы бегущие секунды не инвалидировали весь экран.

    LaunchedEffect(uri) {
        val selected = uri ?: return@LaunchedEffect
        playerError = null
        val freshMedia = player.currentMediaItem?.localConfiguration?.uri != selected
        if (freshMedia) {
            player.setMediaItem(MediaItem.fromUri(selected))
            player.prepare()
        }
        MediaLibraryStore.markPlayed(selected)

        // Продолжаем с места только в одиночном просмотре: в комнате
        // позицией управляет хост.
        if (connectionStatus != ConnectionStatus.Connected && player.currentPosition < 2_000L) {
            val saved = SettingsStore.resumePosition(selected.toString())
            val duration = player.duration
            if (saved > 5_000L && (duration <= 0 || saved < duration - 5_000L)) {
                player.seekTo(saved)
            }
        }
    }

    DisposableEffect(uri) {
        onDispose {
            val selected = uri ?: return@onDispose
            val duration = player.duration
            val position = player.currentPosition
            val save = if (duration > 0 && position < duration - 5_000L) position else 0L
            SettingsStore.setResumePosition(selected.toString(), save)
        }
    }

    LaunchedEffect(sync) {
        sync.remoteAnchor.collect { anchor ->
            if (anchor != null) AppGraph.applyRemoteState(player)
        }
    }

    val inRoom = connectionStatus != ConnectionStatus.Idle
    // Новая комната открывается в том же составе экрана: не показываем
    // панель в состоянии, оставшемся от прошлой комнаты.
    LaunchedEffect(inRoom) {
        if (!inRoom) chatState = ChatDockState.Peek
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
                chatState == ChatDockState.Hidden -> ChatDockState.Peek
                chatState == ChatDockState.Peek -> ChatDockState.Half
                chatState == ChatDockState.Half -> ChatDockState.Full
                else -> ChatDockState.Hidden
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

        if (landscape) {
            Row(modifier = Modifier.fillMaxSize()) {
                Column(modifier = Modifier.weight(1f).fillMaxHeight()) {
                    if (controlsVisible) {
                        PlayerTopBar(
                            title = movieName ?: stringResource(R.string.player_default_title),
                            status = connectionStatus,
                            participantCount = if (participants.size > 2) participants.size else 0,
                            syncError = playbackTicker.syncErrorMs,
                            isHost = AppGraph.connection.isHost,
                            onBack = onBack,
                            onMenu = { menuVisible = true },
                            onChat = onChatClicked,
                            unread = unread,
                        )
                    }
                    VideoArea(
                        player = player,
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
                        landscape = true,
                        modifier = Modifier.weight(1f),
                    )
                }
                if (inRoom && chatState != ChatDockState.Hidden) {
                    ChatDock(
                        messages = messages,
                        unread = unread,
                        state = chatState,
                        connected = historyVisible && connectionStatus == ConnectionStatus.Connected,
                        onStateChange = { chatState = it },
                        onOpenFull = onOpenChat,
                        modifier = Modifier
                            .width(340.dp)
                            .fillMaxHeight(),
                    )
                }
            }
        } else {
            Column(modifier = Modifier.fillMaxSize()) {
                if (controlsVisible) {
                    PlayerTopBar(
                        title = movieName ?: stringResource(R.string.player_default_title),
                        status = connectionStatus,
                        participantCount = if (participants.size > 2) participants.size else 0,
                        syncError = playbackTicker.syncErrorMs,
                        isHost = AppGraph.connection.isHost,
                        onBack = onBack,
                        onMenu = { menuVisible = true },
                        onChat = onChatClicked,
                        unread = unread,
                    )
                }
                VideoArea(
                    player = player,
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
                    landscape = true,
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f),
                )
                val animatedChatHeight by animateDpAsState(chatHeight, label = "chat-height")
                if (inRoom) {
                    ChatDock(
                        messages = messages,
                        unread = unread,
                        state = chatState,
                        connected = historyVisible && connectionStatus == ConnectionStatus.Connected,
                        onStateChange = { chatState = it },
                        onOpenFull = onOpenChat,
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(animatedChatHeight)
                            .imePadding(),
                    )
                }
            }
        }

        if (menuVisible) {
            DropdownMenu(
                expanded = menuVisible,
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
    }
}

private const val SEEK_DISCONTINUITY = 1
