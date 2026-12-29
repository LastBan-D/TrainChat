package dev.trainchat.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Person
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.trainchat.R
import dev.trainchat.connect.ConnectionStatus
import dev.trainchat.di.UiRoomHistoryEntry
import dev.trainchat.di.roomKeyOf
import dev.trainchat.proto.Participant
import dev.trainchat.ui.components.TcAvatar
import dev.trainchat.ui.components.TcSectionHeader
import dev.trainchat.ui.components.TcStatusPill
import dev.trainchat.ui.components.connectionPresentation
import dev.trainchat.ui.state.RoomsStateHolder
import dev.trainchat.ui.util.formatRelativeTime

@Composable
fun RoomsScreen(
    onCreateRoom: () -> Unit,
    onJoinRoom: () -> Unit,
    onOpenWatch: () -> Unit,
    onOpenChat: () -> Unit,
    state: RoomsStateHolder,
) {
    val status by state.connection.status.collectAsState()
    val failure by state.connection.failure.collectAsState()
    val peer by state.connection.peer.collectAsState()
    val participants by state.connection.participants.collectAsState()
    val isHost = state.connection.isHost
    val localId = state.connection.localParticipantId
    val history by state.history.collectAsState()

    val recentRooms = remember(history) { buildRecentRoomRows(history) }

    var confirmClear by remember { mutableStateOf(false) }
    if (confirmClear) ClearRoomsDialog(state::clearHistory) { confirmClear = false }
    var confirmClose by remember { mutableStateOf(false) }
    var reconnectEntry by remember { mutableStateOf<UiRoomHistoryEntry?>(null) }

    val active = status != ConnectionStatus.Idle &&
        status != ConnectionStatus.RoomClosed &&
        status != ConnectionStatus.Failed

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = androidx.compose.foundation.layout.PaddingValues(16.dp, 12.dp, 16.dp, 32.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item {
            Text(
                text = stringResource(R.string.common_rooms),
                style = MaterialTheme.typography.headlineMedium,
                fontWeight = FontWeight.Bold,
            )
            Text(
                text = stringResource(R.string.rooms_subtitle),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }

        if (active) {
            item {
                ActiveRoomCard(
                    status = status,
                    peerName = peer?.name,
                    isHost = isHost,
                    participants = participants,
                    localId = localId,
                    onToggleReady = {
                        val me = participants.firstOrNull { it.id == localId }
                        state.connection.setLocalReady(!(me?.ready ?: false))
                    },
                    onOpenWatch = onOpenWatch,
                    onOpenChat = onOpenChat,
                    onClose = { confirmClose = true },
                )
            }
        } else {
            item {
                RoomEntryActions(onCreateRoom, onJoinRoom)
            }
        }

        // RoomClosed обрабатывает AppNavHost (toast + Home): здесь только Failed.
        if (status == ConnectionStatus.Failed) {
            item {
                RoomFailureCard(failure?.message)
            }
        }

        item {
            TcSectionHeader(
                title = stringResource(R.string.rooms_recent_title),
                actionLabel = if (history.isNotEmpty()) stringResource(R.string.common_clear) else null,
                onAction = if (history.isNotEmpty()) {
                    { confirmClear = true }
                } else {
                    null
                },
            )
        }

        if (history.isEmpty()) {
            item {
                Text(
                    text = stringResource(R.string.rooms_empty_history),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        } else {
            items(recentRooms, key = { it.entry.id }) { row ->
                HistoryRow(
                    entry = row.entry,
                    roomKey = row.roomKey,
                    onClick = { reconnectEntry = row.entry },
                )
            }
            item {
                Spacer(Modifier.height(8.dp))
                Text(
                    text = stringResource(R.string.rooms_reconnect_hint),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }

    RoomDialogs(
        state,
        onCreateRoom,
        confirmClose,
        reconnectEntry,
        onDismissClose = { confirmClose = false },
        onDismissReconnect = { reconnectEntry = null },
    )
}

@Composable
private fun RoomEntryActions(
    onCreateRoom: () -> Unit,
    onJoinRoom: () -> Unit,
) {
    BoxWithConstraints(modifier = Modifier.fillMaxWidth()) {
        val stackActions = maxWidth < 440.dp || LocalDensity.current.fontScale >= 1.2f
        if (stackActions) {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = onCreateRoom, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
                    Text(stringResource(R.string.common_create_room))
                }
                FilledTonalButton(onClick = onJoinRoom, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
                    Text(stringResource(R.string.common_join_room))
                }
            }
        } else {
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Button(onClick = onCreateRoom, modifier = Modifier.weight(1f).heightIn(min = 48.dp)) {
                    Text(stringResource(R.string.common_create_room))
                }
                FilledTonalButton(onClick = onJoinRoom, modifier = Modifier.weight(1f).heightIn(min = 48.dp)) {
                    Text(stringResource(R.string.common_join_room))
                }
            }
        }
    }
}

@Composable
private fun ActiveRoomCard(
    status: ConnectionStatus,
    peerName: String?,
    isHost: Boolean,
    participants: List<Participant>,
    localId: String,
    onToggleReady: () -> Unit,
    onOpenWatch: () -> Unit,
    onOpenChat: () -> Unit,
    onClose: () -> Unit,
) {
    val presentation = connectionPresentation(status, peerName)
    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(24.dp),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surfaceVariant,
        ),
    ) {
        Column(
            modifier = Modifier.padding(18.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                TcAvatar(
                    name = peerName ?: "?",
                    isHost = isHost,
                    size = 48.dp,
                )
                Column(modifier = Modifier.weight(1f).padding(start = 12.dp)) {
                    Text(
                        text = stringResource(if (isHost) R.string.rooms_you_host else R.string.rooms_you_guest),
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.primary,
                    )
                    Text(
                        text = peerName ?: stringResource(R.string.rooms_waiting_participant),
                        style = MaterialTheme.typography.titleLarge,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                TcStatusPill(status = status, peerName = peerName)
            }

            Text(
                text = presentation.detail,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )

            val others = participants.filter { it.id != localId }
            if (others.isNotEmpty()) {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    others.forEach { participant ->
                        val name = participant.name.ifBlank { stringResource(R.string.common_peer) }
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            TcAvatar(
                                name = name,
                                isHost = participant.isHost,
                                size = 32.dp,
                            )
                            Text(
                                text = name,
                                modifier = Modifier.weight(1f),
                                style = MaterialTheme.typography.bodyMedium,
                            )
                            Text(
                                text = stringResource(if (participant.ready) R.string.rooms_ready else R.string.rooms_not_ready),
                                style = MaterialTheme.typography.labelSmall,
                                color = if (participant.ready) {
                                    MaterialTheme.colorScheme.primary
                                } else {
                                    MaterialTheme.colorScheme.onSurfaceVariant
                                },
                            )
                        }
                    }
                }
                val me = participants.firstOrNull { it.id == localId }
                OutlinedButton(
                    onClick = onToggleReady,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(stringResource(if (me?.ready == true) R.string.rooms_i_not_ready else R.string.rooms_i_ready))
                }
            }

            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (status == ConnectionStatus.Connected) {
                    Button(onClick = onOpenWatch) {
                        Icon(Icons.Filled.PlayArrow, contentDescription = null)
                        Text(stringResource(R.string.common_watch), modifier = Modifier.padding(start = 6.dp))
                    }
                    FilledTonalButton(onClick = onOpenChat) {
                        Text(stringResource(R.string.common_chat))
                    }
                }
                TextButton(onClick = onClose) { Text(stringResource(R.string.common_close)) }
            }
        }
    }
}

@Composable
private fun HistoryRow(entry: UiRoomHistoryEntry, roomKey: String?, onClick: () -> Unit) {
    Card(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick),
        shape = RoundedCornerShape(16.dp),
    ) {
        Row(
            modifier = Modifier.padding(14.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Box(
                modifier = Modifier
                    .size(40.dp)
                    .background(
                        color = MaterialTheme.colorScheme.primaryContainer,
                        shape = CircleShape,
                    ),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    imageVector = Icons.Filled.Person,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onPrimaryContainer,
                    modifier = Modifier.size(22.dp),
                )
            }
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = entry.peerName ?: entry.displayName,
                    style = MaterialTheme.typography.titleMedium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                val role = stringResource(if (entry.wasHost) R.string.rooms_was_host else R.string.rooms_was_guest)
                val roomLabel = if (roomKey != null) stringResource(R.string.rooms_key_label, roomKey) else ""
                val lastConnected = formatRelativeTime(LocalResources.current, entry.lastConnectedAt)
                Text(
                    text = stringResource(R.string.rooms_history_meta, role, roomLabel, lastConnected),
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Text("›", modifier = Modifier.clearAndSetSemantics { }, style = MaterialTheme.typography.titleLarge)
        }
    }
}

@Composable
private fun RoomDialogs(
    state: RoomsStateHolder,
    onCreateRoom: () -> Unit,
    confirmClose: Boolean,
    reconnectEntry: UiRoomHistoryEntry?,
    onDismissClose: () -> Unit,
    onDismissReconnect: () -> Unit,
) {
    if (confirmClose) {
        AlertDialog(
            onDismissRequest = { onDismissClose() },
            title = { Text(stringResource(R.string.dialog_close_room_title)) },
            text = { Text(stringResource(R.string.dialog_close_room_message)) },
            confirmButton = {
                TextButton(onClick = {
                    onDismissClose()
                    state.connection.closeRoom()
                }) { Text(stringResource(R.string.common_close)) }
            },
            dismissButton = {
                TextButton(onClick = { onDismissClose() }) { Text(stringResource(R.string.common_cancel)) }
            },
        )
    }

    reconnectEntry?.let { entry ->
        AlertDialog(
            onDismissRequest = { onDismissReconnect() },
            title = { Text(stringResource(R.string.dialog_reconnect_title)) },
            text = {
                val key = runCatching { roomKeyOf(entry) }.getOrNull()
                val suffix = if (key != null) stringResource(R.string.rooms_key_suffix, key) else ""
                Text(
                    if (entry.wasHost) {
                        stringResource(R.string.rooms_reconnect_host, entry.displayName, suffix)
                    } else {
                        stringResource(R.string.rooms_reconnect_guest, entry.peerName ?: entry.displayName, suffix)
                    },
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    onDismissReconnect()
                    if (entry.wasHost) {
                        onCreateRoom()
                    } else {
                        state.connection.join(entry.toPayload())
                    }
                }) { Text(stringResource(if (entry.wasHost) R.string.common_create else R.string.common_join)) }
            },
            dismissButton = {
                TextButton(onClick = { onDismissReconnect() }) { Text(stringResource(R.string.common_cancel)) }
            },
        )
    }
}

@Composable
private fun RoomFailureCard(message: String?) {
    Card(
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.errorContainer,
        ),
        shape = RoundedCornerShape(16.dp),
    ) {
        Column(modifier = Modifier.padding(16.dp)) {
            Text(
                text = stringResource(R.string.common_error_join_failed),
                style = MaterialTheme.typography.titleMedium,
            )
            Text(
                text = message
                    ?: stringResource(R.string.rooms_error_fallback),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onErrorContainer,
            )
        }
    }
}
