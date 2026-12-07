package dev.trainchat.ui.screens

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExtendedFloatingActionButton
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.PlayerView
import dev.trainchat.chat.ChatMessage
import dev.trainchat.connect.ConnectionStatus
import dev.trainchat.diag.DiagnosticsLog
import dev.trainchat.data.SettingsStore
import dev.trainchat.di.AppGraph
import dev.trainchat.media.MovieLibrary
import dev.trainchat.media.PlaybackController
import dev.trainchat.media.RemoteControlGuard
import dev.trainchat.proto.PlaybackAction
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

@OptIn(ExperimentalMaterial3Api::class)
@Suppress("DEPRECATION")
@Composable
fun PlayerScreen(
    onBack: () -> Unit,
    onOpenChat: () -> Unit,
    onOpenSettings: () -> Unit,
    onOpenDiagnostics: () -> Unit,
) {
    val context = LocalContext.current
    val view = LocalView.current
    val uri by MovieLibrary.uri.collectAsState()
    val movieName by MovieLibrary.name.collectAsState()
    val unread by AppGraph.chat.unread.collectAsState()
    val messages by AppGraph.chat.messages.collectAsState()
    val peer by AppGraph.connection.peer.collectAsState()
    val localMedia by MovieLibrary.info.collectAsState()
    val mediaMismatch = localMedia != null &&
        peer?.media != null &&
        !localMedia!!.sameAs(peer!!.media!!)

    var chatVisible by remember { mutableStateOf(false) }
    var menuVisible by remember { mutableStateOf(false) }
    var isPlaying by remember { mutableStateOf(false) }
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = false)

    val player = remember { PlaybackController.get(context) }
    val sync = AppGraph.sync
    val uiScope = rememberCoroutineScope()

    // Событийная публикация: пауза/перемотка уходит сразу, без ожидания тика.
    val publishImmediately = fun(positionMs: Long) {
        uiScope.launch {
            if (AppGraph.connection.isHost &&
                AppGraph.connection.status.value == ConnectionStatus.Connected
            ) {
                try {
                    sync.publish(positionMs, player.playWhenReady)
                } catch (cancelled: kotlinx.coroutines.CancellationException) {
                    throw cancelled
                } catch (_: Throwable) {
                    // нет соединения — следующий тик попробует снова
                }
            }
        }
    }

    DisposableEffect(player) {
        val listener = object : Player.Listener {
            override fun onIsPlayingChanged(playing: Boolean) {
                // Только для UI и пингов: фактическое воспроизведение, не команда.
                isPlaying = playing
                sync.setPlaybackActive(playing)
            }

            override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
                // Намерение пользователя: buffering/seek его не меняют.
                if (AppGraph.connection.isHost) {
                    publishImmediately(player.currentPosition)
                } else if (!RemoteControlGuard.shouldSuppress(player.currentPosition)) {
                    // Пока хост не подтвердит новое состояние, старый якорь
                    // не должен откатывать play/pause пользователя.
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

            override fun onPositionDiscontinuity(
                oldPosition: Player.PositionInfo,
                newPosition: Player.PositionInfo,
                reason: Int,
            ) {
                // Media3: DISCONTINUITY_REASON_SEEK == 1 (не держим unstable API).
                if (reason != SEEK_DISCONTINUITY) return

                if (AppGraph.connection.isHost) {
                    // Перемотка — редкое действие пользователя: якорь уходит
                    // сразу и в экономии, иначе гость ждёт до 8 секунд.
                    DiagnosticsLog.add("хост: перемотка → ${newPosition.positionMs} мс")
                    publishImmediately(newPosition.positionMs)
                } else if (!RemoteControlGuard.shouldSuppress(newPosition.positionMs)) {
                    sync.noteLocalChange()
                    DiagnosticsLog.add("гость: перемотка → ${newPosition.positionMs} мс, команда хосту")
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
        isPlaying = player.isPlaying
        sync.setPlaybackActive(player.isPlaying)
        onDispose {
            player.removeListener(listener)
            // Плеер живёт за пределами экрана: при уходе в чат не останавливаем его.
        }
    }

    DisposableEffect(isPlaying) {
        view.keepScreenOn = isPlaying && SettingsStore.keepScreenOnInPlayer
        onDispose { view.keepScreenOn = false }
    }

    LaunchedEffect(uri) {
        val selected = uri ?: return@LaunchedEffect
        // При возвращении из чата тот же плеер уже загружен — не перезапускаем.
        if (player.currentMediaItem?.localConfiguration?.uri != selected) {
            player.setMediaItem(MediaItem.fromUri(selected))
            player.prepare()
        }
    }

    // Гость реагирует на якорь сразу, а не ждёт следующего опроса.
    // Вся логика применения — в AppGraph, её же использует фоновый цикл.
    LaunchedEffect(sync) {
        sync.remoteAnchor.collect { anchor ->
            if (anchor != null) AppGraph.applyRemoteState(player)
        }
    }

    Scaffold(
        containerColor = Color.Black,
        topBar = {
            TopAppBar(
                title = {
                    Text(
                        text = movieName ?: "Синхронный просмотр",
                        color = Color.White,
                        fontWeight = FontWeight.Medium,
                        maxLines = 1,
                    )
                },
                navigationIcon = {
                    TextButton(onClick = onBack) { Text("Закрыть", color = Color.White) }
                },
                actions = {
                    Box {
                        IconButton(onClick = { menuVisible = true }) {
                            Text(text = "⋮", color = Color.White, fontSize = 24.sp)
                        }
                        DropdownMenu(
                            expanded = menuVisible,
                            onDismissRequest = { menuVisible = false },
                        ) {
                            DropdownMenuItem(
                                text = { Text("Звук и калибровка") },
                                onClick = {
                                    menuVisible = false
                                    onOpenSettings()
                                },
                            )
                            DropdownMenuItem(
                                text = { Text("Диагностика") },
                                onClick = {
                                    menuVisible = false
                                    onOpenDiagnostics()
                                },
                            )
                        }
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(containerColor = Color.Black),
            )
        },
        floatingActionButton = {
            ExtendedFloatingActionButton(
                onClick = { chatVisible = true },
                icon = { Text("💬") },
                text = { Text(if (unread > 0) "Чат · $unread" else "Чат") },
            )
        },
    ) { innerPadding ->
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding),
            contentAlignment = Alignment.Center,
        ) {
            if (uri == null) {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Text(text = "▶", color = Color.White, fontSize = 56.sp)
                    Spacer(Modifier.height(8.dp))
                    Text(
                        text = "Выберите фильм в библиотеке",
                        color = Color.White.copy(alpha = 0.7f),
                    )
                }
            } else {
                AndroidView(
                    modifier = Modifier.fillMaxSize(),
                    factory = { ctx ->
                        PlayerView(ctx).apply {
                            this.player = player
                            useController = true
                        }
                    },
                )
                if (mediaMismatch) {
                    Card(
                        modifier = Modifier
                            .align(Alignment.TopCenter)
                            .padding(12.dp),
                    ) {
                        Text(
                            text = "Файлы, похоже, разные. Синхронизация по времени " +
                                "может не совпасть.",
                            modifier = Modifier.padding(12.dp),
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                }
            }
        }
    }

    if (chatVisible) {
        ModalBottomSheet(
            onDismissRequest = { chatVisible = false },
            sheetState = sheetState,
        ) {
            ChatPeek(
                messages = messages,
                onOpenFull = {
                    chatVisible = false
                    onOpenChat()
                },
            )
        }
    }
}

@Composable
private fun ChatPeek(
    messages: List<ChatMessage>,
    onOpenFull: () -> Unit,
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 20.dp),
    ) {
        Text(text = "Чат", style = MaterialTheme.typography.titleMedium)
        Spacer(Modifier.height(12.dp))

        if (messages.isEmpty()) {
            Text(
                text = "Пока нет сообщений",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        } else {
            LazyColumn(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 220.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                items(messages.takeLast(5), key = { it.id }) { message ->
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = if (message.isMine) {
                            Arrangement.End
                        } else {
                            Arrangement.Start
                        },
                    ) {
                        Card {
                            Text(
                                text = message.text,
                                modifier = Modifier.padding(12.dp),
                                style = MaterialTheme.typography.bodyMedium,
                            )
                        }
                    }
                }
            }
        }

        Spacer(Modifier.height(12.dp))
        Button(onClick = onOpenFull, modifier = Modifier.fillMaxWidth()) {
            Text("Открыть чат")
        }
        Spacer(Modifier.height(16.dp))
    }
}

/** Media3 DISCONTINUITY_REASON_SEEK. Константа unstable API, поэтому храним значение здесь. */
private const val SEEK_DISCONTINUITY = 1
