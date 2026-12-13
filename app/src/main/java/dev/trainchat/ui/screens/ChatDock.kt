package dev.trainchat.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.interaction.collectIsDraggedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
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
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.trainchat.R
import dev.trainchat.chat.ChatMessage
import dev.trainchat.di.AppGraph
import kotlinx.coroutines.launch

internal enum class ChatDockState { Hidden, Peek, Half, Full }

@Composable
internal fun ChatDock(
    messages: List<ChatMessage>,
    unread: Int,
    state: ChatDockState,
    connected: Boolean,
    onStateChange: (ChatDockState) -> Unit,
    onOpenFull: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val listState = rememberLazyListState()
    val historyRoom by AppGraph.chat.historyRoom.collectAsState()
    var draft by remember(historyRoom) { mutableStateOf("") }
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
