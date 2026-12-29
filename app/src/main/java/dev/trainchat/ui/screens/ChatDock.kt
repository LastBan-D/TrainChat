package dev.trainchat.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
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
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import dev.trainchat.R
import dev.trainchat.chat.ChatMessage
import dev.trainchat.chat.ChatRepository
import dev.trainchat.chat.MessageStatus
import dev.trainchat.model.hasIncompleteImage
import dev.trainchat.ui.chat.NewerHistoryControls
import dev.trainchat.ui.chat.loadHistoryKeepingAnchor
import dev.trainchat.ui.chat.olderHistoryAction
import dev.trainchat.ui.chat.rememberChatAutoscroll
import kotlinx.coroutines.launch

/**
 * Marks incoming messages read only while the chat is actually visible and the
 * app is RESUMED. Shared by the full chat screen and the expanded player dock so
 * a backgrounded app never notifies about a message the user already saw.
 */
@Suppress("FunctionNaming")
@Composable
internal fun MarkReadWhenResumed(
    messages: List<ChatMessage>,
    repository: ChatRepository,
    visible: Boolean,
) {
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val currentMessages by rememberUpdatedState(messages)
    LaunchedEffect(repository, lifecycle, visible) {
        if (!visible) return@LaunchedEffect
        lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            // markRead updates local status before sending the receipt. Collect sequentially
            // so that recomposition from this update cannot cancel the outgoing receipt.
            snapshotFlow {
                currentMessages.filter {
                    !it.isMine && !it.isSystem && !it.hasIncompleteImage && it.status != MessageStatus.Read
                }.map { it.id }
            }.collect { unreadIds ->
                if (unreadIds.isNotEmpty()) repository.markRead()
            }
        }
    }
}

@Composable
internal fun ChatDock(
    messages: List<ChatMessage>,
    unread: Int,
    state: ChatDockState,
    connected: Boolean,
    onStateChange: (ChatDockState) -> Unit,
    onOpenFull: () -> Unit,
    repository: ChatRepository,
    modifier: Modifier = Modifier,
    draft: MutableState<String>? = null,
) {
    val listState = rememberLazyListState()
    val historyRoom by repository.historyRoom.collectAsState()
    val dockDraft = draft ?: rememberSaveable { mutableStateOf("") }
    var lastRoom by rememberSaveable { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()
    val snackbarHostState = remember { SnackbarHostState() }
    val followBottom = rememberChatAutoscroll(listState)
    val editor = remember(repository, scope, listState, snackbarHostState, followBottom, dockDraft) {
        DockEditor(repository, scope, listState, snackbarHostState, dockDraft, followBottom)
    }

    LaunchedEffect(historyRoom) {
        val room = historyRoom ?: return@LaunchedEffect
        if (lastRoom != null && lastRoom != room) {
            editor.draft = ""
            editor.sendFailed = false
        }
        lastRoom = room
    }
    val hasOlder by repository.hasOlder.collectAsState()
    val recent by repository.notificationMessages.collectAsState()
    val hasNewer by repository.hasNewer.collectAsState()
    val loadingOlder by repository.loadingOlder.collectAsState()
    val olderHistoryIssue by repository.olderHistoryIssue.collectAsState()
    val showOlderHeader = hasOlder || loadingOlder || olderHistoryIssue
    val requestOlder = remember(scope, repository, listState) { olderHistoryAction(scope, repository, listState) }

    // Как в ChatScreen: следуем за новыми сообщениями, пока пользователь не
    // отлистал вверх. Иначе док дёргал список вниз при каждом сообщении.
    LaunchedEffect(messages.size, messages.lastOrNull()?.id, state, hasNewer) {
        if (state == ChatDockState.Hidden || state == ChatDockState.Peek || hasNewer) return@LaunchedEffect
        if (!ChatAutoscrollPolicy.shouldScroll(messages.size, editor.followBottom)) return@LaunchedEffect
        listState.animateScrollToItem(messages.lastIndex + if (showOlderHeader) 1 else 0)
    }
    BoxWithConstraints(modifier = modifier) {
        val compact = maxHeight < 220.dp
        MarkReadWhenResumed(
            messages = messages,
            repository = repository,
            visible = !compact && (state == ChatDockState.Half || state == ChatDockState.Full),
        )
        Surface(
            modifier = Modifier.fillMaxSize(),
            color = MaterialTheme.colorScheme.surface,
            tonalElevation = 3.dp,
        ) {
            Column(modifier = Modifier.fillMaxSize()) {
                DockHeader(
                    if (hasNewer && messages.isNotEmpty()) recent else messages,
                    unread,
                    state,
                    connected,
                    onStateChange,
                    onOpenFull,
                    compact,
                )
                if (state != ChatDockState.Hidden && state != ChatDockState.Peek) {
                    if (!compact) {
                        editor.DockHistory(
                            messages,
                            connected,
                            hasNewer,
                            loadingOlder,
                            olderHistoryIssue,
                            showOlderHeader,
                            requestOlder,
                            Modifier.weight(1f).fillMaxWidth(),
                        )
                    }
                    editor.DockComposer(connected, hasNewer, onOpenFull, compact)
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
        SnackbarHost(
            hostState = snackbarHostState,
            modifier = Modifier.align(Alignment.BottomCenter).padding(12.dp),
        )
    }
}

@Composable
internal fun chatTitle(unread: Int): String = if (unread > 0) {
    stringResource(R.string.common_chat_unread, unread)
} else {
    stringResource(R.string.common_chat)
}

@Composable
private fun DockHeader(
    messages: List<ChatMessage>,
    unread: Int,
    state: ChatDockState,
    connected: Boolean,
    onStateChange: (ChatDockState) -> Unit,
    onOpenFull: () -> Unit,
    compact: Boolean,
) {
    val photoLabel = stringResource(R.string.common_photo)
    if (!compact) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(18.dp)
                .clickable(onClickLabel = stringResource(R.string.common_chat)) {
                    onStateChange(state.step(expand = state != ChatDockState.Full))
                }
                .pointerInput(state) {
                    var dragTotal = 0f
                    val dragThreshold = 30.dp.toPx()
                    detectVerticalDragGestures(
                        onDragStart = { dragTotal = 0f },
                        onDragCancel = { dragTotal = 0f },
                        onVerticalDrag = { _, delta -> dragTotal += delta },
                        onDragEnd = {
                            if (dragTotal < -dragThreshold) {
                                onStateChange(state.step(expand = true))
                            } else if (dragTotal > dragThreshold) {
                                onStateChange(state.step(expand = false))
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
    }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable {
                onStateChange(state.step(expand = state != ChatDockState.Full))
            }
            .then(if (compact) Modifier.heightIn(min = 40.dp) else Modifier)
            .padding(horizontal = 16.dp, vertical = if (compact) 0.dp else 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = chatTitle(unread),
                style = MaterialTheme.typography.titleMedium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (state == ChatDockState.Hidden || state == ChatDockState.Peek || !connected) {
                val lastMessage = messages.lastOrNull()
                val lastPreview = when {
                    lastMessage == null -> stringResource(R.string.common_no_messages)
                    lastMessage.text.isNotBlank() -> lastMessage.text
                    lastMessage.imageBase64 != null -> photoLabel
                    else -> stringResource(R.string.common_message)
                }
                Text(
                    text = if (!connected) {
                        stringResource(R.string.player_chat_offline)
                    } else {
                        lastPreview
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
        }
        if (compact && state != ChatDockState.Hidden && state != ChatDockState.Peek) {
            val openFullLabel = stringResource(R.string.player_open_full_chat)
            Text(
                text = openFullLabel,
                modifier = Modifier.clickable(
                    onClickLabel = openFullLabel,
                    role = Role.Button,
                    onClick = onOpenFull,
                ).padding(horizontal = 8.dp, vertical = 4.dp),
                maxLines = 1,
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
            maxLines = 1,
        )
    }
}

@Composable
private fun DockEditor.DockComposer(connected: Boolean, hasNewer: Boolean, onOpenFull: () -> Unit, compact: Boolean) {
    val sendFailedText = stringResource(R.string.chat_send_failed)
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
    if (sendFailed) {
        Text(
            text = sendFailedText,
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 2.dp),
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.error,
        )
    }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 56.dp)
            .padding(horizontal = 8.dp, vertical = if (compact) 0.dp else 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        ChatComposer(
            draft = draft,
            onDraftChange = {
                draft = it
                if (sendFailed) sendFailed = false
            },
            modifier = Modifier.weight(1f).heightIn(min = if (compact) 56.dp else 48.dp),
            placeholder = stringResource(if (connected) R.string.common_message else R.string.common_no_connection),
            compact = true,
        )
        IconButton(
            onClick = {
                // Черновик чистится только после отправки: без флага
                // второе нажатие до завершения первой отправки
                // отправляло тот же текст повторно.
                if (sendInFlight) return@IconButton
                val text = draft
                if (text.isNotBlank() && connected) {
                    sendInFlight = true
                    sendFailed = false
                    scope.launch {
                        try {
                            val sent = repository.send(text)
                            if (sent == null) {
                                sendFailed = true
                            } else {
                                if (draft == text) draft = ""
                                if (sent.status == MessageStatus.Failed && compact) {
                                    sendFailed = true
                                    onOpenFull()
                                }
                                followBottom = true
                                if (hasNewer) repository.openRecentHistory()
                            }
                        } finally {
                            sendInFlight = false
                        }
                    }
                }
            },
            enabled = draft.isNotBlank() && connected && !sendInFlight,
        ) {
            Icon(Icons.AutoMirrored.Filled.Send, contentDescription = stringResource(R.string.common_send))
        }
    }
    if (!compact) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 4.dp),
            horizontalArrangement = Arrangement.End,
        ) {
            TextButton(onClick = onOpenFull) { Text(stringResource(R.string.player_open_full_chat)) }
        }
    }
}

@Composable
private fun DockEditor.DockMessage(message: ChatMessage, connected: Boolean) {
    val photoLabel = stringResource(R.string.common_photo)
    val retryFailedText = stringResource(R.string.chat_resend_failed)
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
                if (message.isMine && message.status == MessageStatus.Failed) {
                    Text(
                        text = stringResource(R.string.chat_state_failed),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                    TextButton(
                        enabled = connected,
                        onClick = {
                            scope.launch {
                                if (!repository.retry(message.id)) {
                                    snackbarHostState.showSnackbar(retryFailedText)
                                }
                            }
                        },
                    ) {
                        Text(stringResource(R.string.common_retry))
                    }
                }
            }
        }
    }
}

@Composable
private fun DockEditor.DockHistory(
    messages: List<ChatMessage>,
    connected: Boolean,
    hasNewer: Boolean,
    loadingOlder: Boolean,
    olderHistoryIssue: Boolean,
    showOlderHeader: Boolean,
    requestOlder: () -> Unit,
    modifier: Modifier,
) {
    val historyRoom by repository.historyRoom.collectAsState()
    var newerHistoryFailed by remember(historyRoom) { mutableStateOf(false) }
    val loadOlderText = stringResource(R.string.chat_load_older)
    val loadingOlderText = stringResource(R.string.chat_loading_older)
    val olderHistoryErrorText = stringResource(R.string.chat_older_history_error)
    val retryOlderText = stringResource(R.string.common_retry)
    if (hasNewer) {
        NewerHistoryControls(
            loading = loadingOlder,
            onNewer = {
                scope.launch {
                    followBottom = false
                    newerHistoryFailed = !loadHistoryKeepingAnchor(repository, listState, newer = true)
                }
            },
            onRecent = {
                scope.launch {
                    followBottom = true
                    newerHistoryFailed = !repository.openRecentHistory()
                }
            },
        )
        if (newerHistoryFailed) {
            Text(
                text = stringResource(R.string.chat_newer_history_error),
                modifier = Modifier.padding(horizontal = 12.dp),
                color = MaterialTheme.colorScheme.error,
                style = MaterialTheme.typography.labelSmall,
            )
        }
    }
    LazyColumn(
        state = listState,
        modifier = modifier,
        contentPadding = androidx.compose.foundation.layout.PaddingValues(12.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        if (showOlderHeader) {
            item(key = "dock-older-history") {
                Box(
                    modifier = Modifier.fillMaxWidth(),
                    contentAlignment = Alignment.Center,
                ) {
                    if (loadingOlder) {
                        Text(
                            text = loadingOlderText,
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    } else if (olderHistoryIssue) {
                        Column(horizontalAlignment = Alignment.CenterHorizontally) {
                            Text(
                                text = olderHistoryErrorText,
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.error,
                            )
                            TextButton(onClick = requestOlder) {
                                Text(retryOlderText, style = MaterialTheme.typography.labelSmall)
                            }
                        }
                    } else {
                        TextButton(onClick = requestOlder) {
                            Text(loadOlderText, style = MaterialTheme.typography.labelSmall)
                        }
                    }
                }
            }
        }
        items(messages, key = { it.id }) { message ->
            DockMessage(message, connected)
        }
    }
}
