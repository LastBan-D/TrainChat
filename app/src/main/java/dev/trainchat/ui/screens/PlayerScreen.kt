package dev.trainchat.ui.screens

import androidx.compose.animation.core.animateDpAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.interaction.collectIsDraggedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.filled.Email
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.Person
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.Stable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.annotation.OptIn
import androidx.compose.ui.viewinterop.AndroidView
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.DefaultMediaDescriptionAdapter
import androidx.media3.ui.PlayerNotificationManager
import androidx.media3.ui.PlayerView
import dev.trainchat.MainActivity
import dev.trainchat.R
import dev.trainchat.chat.ChatMessage
import dev.trainchat.connect.ConnectionStatus
import dev.trainchat.data.SettingsStore
import dev.trainchat.di.AppGraph
import dev.trainchat.diag.DiagnosticsLog
import dev.trainchat.media.MediaLibraryStore
import dev.trainchat.media.MovieLibrary
import dev.trainchat.media.PlaybackController
import dev.trainchat.media.RemoteControlGuard
import dev.trainchat.proto.PlaybackAction
import dev.trainchat.ui.theme.LocalTcStatusColors
import dev.trainchat.ui.util.formatPosition
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

private enum class ChatDockState { Hidden, Peek, Half, Full }

/**
 * Тик плеера: позиция, длительность, «играем» и ошибка синхронизации.
 *
 * Значения живут в отдельном holder'е, а не в состояниях PlayerScreen:
 * чтение state-переменной в теле композабла инвалидирует его целиком, а тик
 * каждые 500 мс в корне ~1100-строчного экрана пересобирал бы весь UI —
 * включая LazyColumn чата. Идентичность holder'а не меняется, поэтому
 * рекомпозицию от тика получают только те композаблы, которые читают
 * `.value` в своём теле (PlayerControls, PlayerTopBar), а корень и чат — нет.
 */
@Stable
private class PlaybackTicker {
    val positionMs = mutableStateOf(0L)
    val durationMs = mutableStateOf(0L)
    val isPlaying = mutableStateOf(false)
    val syncErrorMs = mutableStateOf<Long?>(null)
}

/**
 * Тик каждые 500 мс: те же значения и та же периодичность, что были
 * в `LaunchedEffect(player)` у корня PlayerScreen, только изолированные
 * от остального экрана. Холдер и цикл живут по ключу `player` — он не
 * меняется, пока открыт экран, поэтому поведение не отличается от
 * прежних `remember`-состояний в корне.
 */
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
    val messages by AppGraph.chat.messages.collectAsState()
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
    val playbackChannelName = stringResource(R.string.player_channel_name)
    val playerFileErrorText = stringResource(R.string.player_error_file)
    var chatState by remember { mutableStateOf(ChatDockState.Peek) }
    var controlsVisible by remember { mutableStateOf(true) }
    var fullscreen by remember { mutableStateOf(false) }
    val player = remember { PlaybackController.get(context) }
    // Тик позиции изолирован в holder: корень не читает бегущие секунды,
    // иначе весь экран (включая чат) пересобирался бы каждые 500 мс.
    val playbackTicker = rememberPlaybackTicker(player)
    val isPlaying by playbackTicker.isPlaying
    val mediaSession = remember { PlaybackController.mediaSession(context) }
    val playbackNotification = remember(playbackChannelName) {
        val channelId = "playback"
        context.getSystemService(android.app.NotificationManager::class.java)
            ?.createNotificationChannel(
                android.app.NotificationChannel(
                    channelId,
                    playbackChannelName,
                    android.app.NotificationManager.IMPORTANCE_LOW,
                ),
            )
        val openIntent = android.app.PendingIntent.getActivity(
            context,
            2,
            android.content.Intent(context, MainActivity::class.java),
            android.app.PendingIntent.FLAG_UPDATE_CURRENT or
                android.app.PendingIntent.FLAG_IMMUTABLE,
        )
        PlayerNotificationManager.Builder(context, 3001, channelId)
            .setMediaDescriptionAdapter(DefaultMediaDescriptionAdapter(openIntent))
            .setSmallIconResourceId(R.drawable.ic_launcher_foreground)
            .build()
            .apply {
                setMediaSessionToken(mediaSession.platformToken)
                setUsePreviousAction(false)
                setUseNextAction(false)
                setUseStopAction(false)
            }
    }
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
    val playbackIntent = fun(): Boolean =
        player.currentMediaItem != null &&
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

    DisposableEffect(playbackNotification) {
        playbackNotification.setPlayer(player)
        onDispose { playbackNotification.setPlayer(null) }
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
                } else if ((reason == Player.PLAY_WHEN_READY_CHANGE_REASON_USER_REQUEST ||
                        reason == Player.PLAY_WHEN_READY_CHANGE_REASON_REMOTE) &&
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
                    connected = connectionStatus == ConnectionStatus.Connected,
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
                    connected = connectionStatus == ConnectionStatus.Connected,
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

@Composable
private fun PlayerTopBar(
    title: String,
    status: ConnectionStatus,
    participantCount: Int,
    // State, а не готовое значение: корень не должен читать тик синхронизации,
    // иначе 500-мс обновление снова пересобирало бы весь экран.
    syncError: State<Long?>,
    isHost: Boolean,
    onBack: () -> Unit,
    onMenu: () -> Unit,
    onChat: () -> Unit,
    unread: Int,
) {
    // Обычное val, а не делегат: локальный val даёт smart cast (значение
    // Long? проверяется на null ниже), у делегированного свойства его нет.
    val syncErrorMs = syncError.value
    val colors = LocalTcStatusColors.current
    val hasRoom = status != ConnectionStatus.Idle
    val (syncLabel, syncColor) = when {
        status == ConnectionStatus.Connected && !isHost && syncErrorMs == null ->
            // Якоря/смещения ещё нет: честно показываем, что данных нет,
            // вместо «Синхронно» при возможном расхождении.
            stringResource(R.string.player_sync_pending) to colors.warning

        status == ConnectionStatus.Connected -> stringResource(R.string.player_sync_ok) to colors.connected
        status == ConnectionStatus.Reconnecting ||
            status == ConnectionStatus.Connecting ||
            status == ConnectionStatus.Handshaking -> stringResource(R.string.player_sync_catching) to colors.warning

        else -> stringResource(R.string.common_no_connection) to colors.error
    }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .background(Color.Black.copy(alpha = 0.72f))
            .padding(horizontal = 4.dp, vertical = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        TextButton(onClick = onBack) {
            Text(stringResource(R.string.common_back), color = Color.White)
        }
        Text(
            text = title,
            modifier = Modifier.weight(1f),
            style = MaterialTheme.typography.titleMedium,
            color = Color.White,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        if (hasRoom && participantCount > 0) {
            Icon(
                Icons.Filled.Person,
                contentDescription = null,
                tint = Color.White,
                modifier = Modifier.size(16.dp),
            )
            Text(
                text = participantCount.toString(),
                style = MaterialTheme.typography.labelSmall,
                color = Color.White,
                modifier = Modifier.padding(start = 2.dp, end = 6.dp),
            )
        }
        if (hasRoom) {
            val driftLabel = if (status == ConnectionStatus.Connected && syncErrorMs != null) {
                val value = syncErrorMs
                val sign = if (value > 0) "+" else ""
                stringResource(R.string.player_sync_drift, syncLabel, sign, value)
            } else {
                syncLabel
            }
            Text(
                text = driftLabel,
                style = MaterialTheme.typography.labelSmall,
                color = syncColor,
                modifier = Modifier.padding(horizontal = 6.dp),
            )
        }
        if (hasRoom) {
        IconButton(onClick = onChat) {
            Box {
                Icon(Icons.Filled.Email, contentDescription = stringResource(R.string.common_chat), tint = Color.White)
                if (unread > 0) {
                    Text(
                        text = unread.toString(),
                        modifier = Modifier
                            .align(Alignment.TopEnd)
                            .clip(CircleShape)
                            .background(MaterialTheme.colorScheme.primary)
                            .padding(horizontal = 4.dp),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onPrimary,
                    )
                }
            }
        }
        }
        IconButton(onClick = onMenu) {
            Icon(Icons.Filled.MoreVert, contentDescription = stringResource(R.string.common_more), tint = Color.White)
        }
    }
}

@OptIn(UnstableApi::class)
@Composable
private fun VideoArea(
    player: ExoPlayer,
    uri: android.net.Uri?,
    mismatchLabel: String?,
    playerError: String?,
    // Holder вместо трёх значений: сама область видео не читает позицию в теле
    // композабла и не рекомпозуется каждые 500 мс вместе с тиком.
    ticker: PlaybackTicker,
    controlsVisible: Boolean,
    onTap: () -> Unit,
    onTogglePlay: () -> Unit,
    onSeek: (Long) -> Unit,
    onOpenLibrary: () -> Unit,
    landscape: Boolean,
    modifier: Modifier = Modifier,
) {
    Column(modifier = modifier) {
        Box(
            modifier = if (landscape) {
                Modifier.fillMaxWidth().weight(1f)
            } else {
                Modifier.fillMaxWidth().aspectRatio(16f / 9f)
            },
            contentAlignment = Alignment.Center,
        ) {
            if (uri == null) {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Text(stringResource(R.string.common_choose_movie), color = Color.White, style = MaterialTheme.typography.titleLarge)
                    TextButton(onClick = onOpenLibrary) { Text(stringResource(R.string.common_open_library)) }
                }
            } else {
                AndroidView(
                    modifier = Modifier.fillMaxSize(),
                    factory = { ctx ->
                        PlayerView(ctx).apply {
                            this.player = player
                            useController = false
                            resizeMode = AspectRatioFrameLayout.RESIZE_MODE_FIT
                        }
                    },
                )
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .pointerInput(Unit) {
                            detectTapGestures(
                                onTap = { onTap() },
                                onDoubleTap = { offset ->
                                    val delta = if (offset.x > size.width / 2f) 10_000L else -10_000L
                                    // Читаем состояние прямо в обработчике жеста:
                                    // подписка на State здесь не создаётся, поэтому
                                    // двойной тап не инвалидирует видео-область, а
                                    // значения всегда свежие (без rememberUpdatedState).
                                    val position = ticker.positionMs.value
                                    val duration = ticker.durationMs.value
                                    val max = duration.takeIf { it > 0 } ?: Long.MAX_VALUE
                                    onSeek((position + delta).coerceIn(0L, max))
                                },
                            )
                        },
                )
                if (mismatchLabel != null) {
                    Card(
                        modifier = Modifier
                            .align(Alignment.TopCenter)
                            .padding(12.dp),
                        colors = CardDefaults.cardColors(
                            containerColor = MaterialTheme.colorScheme.errorContainer,
                        ),
                    ) {
                        Text(
                            text = mismatchLabel,
                            modifier = Modifier.padding(10.dp),
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                }
                if (playerError != null) {
                    Card(
                        modifier = Modifier
                            .align(Alignment.Center)
                            .padding(16.dp),
                        colors = CardDefaults.cardColors(
                            containerColor = MaterialTheme.colorScheme.errorContainer,
                        ),
                    ) {
                        Column(modifier = Modifier.padding(14.dp)) {
                            Text(
                                text = stringResource(R.string.player_error_title),
                                style = MaterialTheme.typography.titleMedium,
                            )
                            Text(
                                text = playerError,
                                style = MaterialTheme.typography.bodySmall,
                                maxLines = 3,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                }
            }
        }
        if (controlsVisible) {
            PlayerControls(
                ticker = ticker,
                onTogglePlay = onTogglePlay,
                onSeek = onSeek,
            )
        }
    }
}

@Suppress("DEPRECATION")
@Composable
private fun PlayerControls(
    ticker: PlaybackTicker,
    onTogglePlay: () -> Unit,
    onSeek: (Long) -> Unit,
) {
    // Единственное место, читающее тик в теле: инвалидация каждые 500 мс
    // остаётся внутри панели управления и не задевает остальной экран.
    val isPlaying by ticker.isPlaying
    val positionMs by ticker.positionMs
    val durationMs by ticker.durationMs
    var scrub by remember { mutableFloatStateOf(-1f) }
    val sliderValue = if (scrub >= 0f) scrub else positionMs.toFloat()
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .background(Color.Black.copy(alpha = 0.72f))
            .padding(horizontal = 12.dp, vertical = 4.dp),
    ) {
        Slider(
            value = sliderValue.coerceIn(0f, durationMs.toFloat().coerceAtLeast(1f)),
            onValueChange = { scrub = it },
            onValueChangeFinished = {
                if (scrub >= 0f) onSeek(scrub.toLong())
                scrub = -1f
            },
            valueRange = 0f..durationMs.toFloat().coerceAtLeast(1f),
            enabled = durationMs > 0,
        )
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                text = formatPosition(positionMs),
                color = Color.White,
                style = MaterialTheme.typography.labelSmall,
            )
            Spacer(Modifier.weight(1f))
            TextButton(onClick = { onSeek((positionMs - 10_000).coerceAtLeast(0)) }) {
                Text(stringResource(R.string.player_seek_back), color = Color.White)
            }
            IconButton(onClick = onTogglePlay) {
                if (isPlaying) {
                    Icon(
                        painter = painterResource(R.drawable.ic_pause),
                        contentDescription = stringResource(R.string.player_cd_pause),
                        tint = Color.White,
                        modifier = Modifier.size(32.dp),
                    )
                } else {
                    Icon(
                        imageVector = Icons.Filled.PlayArrow,
                        contentDescription = stringResource(R.string.player_cd_play),
                        tint = Color.White,
                        modifier = Modifier.size(32.dp),
                    )
                }
            }
            TextButton(onClick = { onSeek(positionMs + 10_000) }) {
                Text(stringResource(R.string.player_seek_forward), color = Color.White)
            }
            Spacer(Modifier.weight(1f))
            Text(
                text = formatPosition(durationMs),
                color = Color.White,
                style = MaterialTheme.typography.labelSmall,
            )
        }
    }
}

@Composable
private fun ChatDock(
    messages: List<ChatMessage>,
    unread: Int,
    state: ChatDockState,
    connected: Boolean,
    onStateChange: (ChatDockState) -> Unit,
    onOpenFull: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val listState = rememberLazyListState()
    var draft by remember { mutableStateOf("") }
    var dragTotal by remember { mutableFloatStateOf(0f) }
    val scope = rememberCoroutineScope()
    val photoLabel = stringResource(R.string.common_photo)

    // Как в ChatScreen: следуем за новыми сообщениями, пока пользователь не
    // отлистал вверх. Иначе док дёргал список вниз при каждом сообщении.
    var followBottom by remember { mutableStateOf(true) }
    val isDragged by listState.interactionSource.collectIsDraggedAsState()
    var dragInProgress by remember { mutableStateOf(false) }
    LaunchedEffect(isDragged) {
        if (isDragged) {
            dragInProgress = true
        } else if (dragInProgress) {
            followBottom = ChatAutoscrollPolicy.followBottomAfterDrag(listState.canScrollForward)
            dragInProgress = false
        }
    }
    LaunchedEffect(messages.size, messages.lastOrNull()?.id, state) {
        if (state == ChatDockState.Hidden || state == ChatDockState.Peek) return@LaunchedEffect
        if (!ChatAutoscrollPolicy.shouldScroll(messages.size, followBottom)) return@LaunchedEffect
        listState.animateScrollToItem(messages.lastIndex)
    }

    Surface(
        modifier = modifier,
        color = MaterialTheme.colorScheme.surface,
        tonalElevation = 3.dp,
    ) {
        Column(modifier = Modifier.fillMaxSize()) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(18.dp)
                    .pointerInput(state) {
                        detectVerticalDragGestures(
                            onVerticalDrag = { _, delta -> dragTotal += delta },
                            onDragEnd = {
                                if (dragTotal < -30f) {
                                    onStateChange(
                                        when (state) {
                                            ChatDockState.Hidden -> ChatDockState.Peek
                                            ChatDockState.Peek -> ChatDockState.Half
                                            ChatDockState.Half -> ChatDockState.Full
                                            ChatDockState.Full -> ChatDockState.Full
                                        },
                                    )
                                } else if (dragTotal > 30f) {
                                    onStateChange(
                                        when (state) {
                                            ChatDockState.Hidden -> ChatDockState.Hidden
                                            ChatDockState.Peek -> ChatDockState.Hidden
                                            ChatDockState.Half -> ChatDockState.Peek
                                            ChatDockState.Full -> ChatDockState.Half
                                        },
                                    )
                                }
                                dragTotal = 0f
                            },
                        )
                    },
                contentAlignment = Alignment.Center,
            ) {
                Box(
                    modifier = Modifier
                        .width(36.dp)
                        .height(4.dp)
                        .clip(CircleShape)
                        .background(MaterialTheme.colorScheme.outlineVariant),
                )
            }
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable {
                        onStateChange(
                            when (state) {
                                ChatDockState.Hidden -> ChatDockState.Peek
                                ChatDockState.Peek -> ChatDockState.Half
                                ChatDockState.Half -> ChatDockState.Full
                                ChatDockState.Full -> ChatDockState.Half
                            },
                        )
                    }
                    .padding(horizontal = 16.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = if (unread > 0) stringResource(R.string.common_chat_unread, unread) else stringResource(R.string.common_chat),
                        style = MaterialTheme.typography.titleMedium,
                    )
                    Text(
                        text = if (!connected) {
                            stringResource(R.string.player_chat_offline)
                        } else {
                            messages.lastOrNull()?.text ?: stringResource(R.string.common_no_messages)
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = if (connected) {
                            MaterialTheme.colorScheme.onSurfaceVariant
                        } else {
                            MaterialTheme.colorScheme.error
                        },
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                Text(
                    text = when (state) {
                        ChatDockState.Hidden -> stringResource(R.string.player_dock_open)
                        ChatDockState.Peek -> stringResource(R.string.player_dock_expand)
                        ChatDockState.Half -> stringResource(R.string.common_more)
                        ChatDockState.Full -> stringResource(R.string.player_dock_collapse)
                    },
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.primary,
                )
            }

            if (state != ChatDockState.Hidden && state != ChatDockState.Peek) {
                LazyColumn(
                    state = listState,
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth(),
                    contentPadding = androidx.compose.foundation.layout.PaddingValues(12.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    items(messages, key = { it.id }) { message ->
                        if (message.isSystem) {
                            Text(
                                text = message.text,
                                modifier = Modifier.fillMaxWidth(),
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                textAlign = androidx.compose.ui.text.style.TextAlign.Center,
                            )
                        } else {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = if (message.isMine) Arrangement.End else Arrangement.Start,
                            ) {
                                Column(
                                    horizontalAlignment = if (message.isMine) Alignment.End else Alignment.Start,
                                ) {
                                    if (!message.isMine) {
                                        message.senderName?.let { sender ->
                                            Text(
                                                text = sender,
                                                style = MaterialTheme.typography.labelSmall,
                                                color = MaterialTheme.colorScheme.primary,
                                            )
                                        }
                                    }
                                    Card(
                                        shape = RoundedCornerShape(14.dp),
                                        colors = CardDefaults.cardColors(
                                            containerColor = if (message.isMine) {
                                                MaterialTheme.colorScheme.primaryContainer
                                            } else {
                                                MaterialTheme.colorScheme.surfaceVariant
                                            },
                                        ),
                                    ) {
                                        Text(
                                            text = message.text.ifBlank { photoLabel },
                                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 7.dp),
                                            style = MaterialTheme.typography.bodyMedium,
                                        )
                                    }
                                    if (message.reactions.isNotEmpty()) {
                                        Text(
                                            text = message.reactions.entries.joinToString(" ") {
                                                "${it.key} ${it.value}"
                                            },
                                            style = MaterialTheme.typography.labelSmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
                if (!connected) {
                    Surface(
                        color = MaterialTheme.colorScheme.errorContainer,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text(
                            text = stringResource(R.string.player_chat_offline_hint),
                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onErrorContainer,
                        )
                    }
                }
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    OutlinedTextField(
                        value = draft,
                        onValueChange = { draft = it.take(dev.trainchat.chat.ChatRepository.MAX_TEXT_CHARS) },
                        modifier = Modifier.weight(1f),
                        placeholder = {
                            Text(
                                if (connected) {
                                    stringResource(R.string.common_message)
                                } else {
                                    stringResource(R.string.common_no_connection)
                                },
                            )
                        },
                        maxLines = 3,
                    )
                    IconButton(
                        onClick = {
                            val text = draft
                            if (text.isNotBlank() && connected) {
                                draft = ""
                                followBottom = true
                                scope.launch { AppGraph.chat.send(text) }
                            }
                        },
                        enabled = draft.isNotBlank() && connected,
                    ) {
                        Icon(Icons.AutoMirrored.Filled.Send, contentDescription = stringResource(R.string.common_send))
                    }
                }
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 12.dp, vertical = 4.dp),
                    horizontalArrangement = Arrangement.End,
                ) {
                    TextButton(onClick = onOpenFull) { Text(stringResource(R.string.player_open_full_chat)) }
                }
            } else if (state == ChatDockState.Peek) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 4.dp),
                    horizontalArrangement = Arrangement.End,
                ) {
                    TextButton(onClick = onOpenFull) { Text(stringResource(R.string.player_open_chat)) }
                }
            }
        }
    }
}

private const val SEEK_DISCONTINUITY = 1
