package dev.trainchat.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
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
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.trainchat.connect.ConnectionStatus
import dev.trainchat.data.RoomHistoryEntry
import dev.trainchat.proto.Participant
import dev.trainchat.data.RoomHistoryRepository
import dev.trainchat.di.AppGraph
import dev.trainchat.ui.components.TcAvatar
import dev.trainchat.ui.components.TcSectionHeader
import dev.trainchat.ui.components.TcStatusPill
import dev.trainchat.ui.components.connectionPresentation
import dev.trainchat.ui.util.formatRelativeTime

@Composable
fun RoomsScreen(
    onCreateRoom: () -> Unit,
    onJoinRoom: () -> Unit,
    onOpenWatch: () -> Unit,
    onOpenChat: () -> Unit,
) {
    val status by AppGraph.connection.status.collectAsState()
    val peer by AppGraph.connection.peer.collectAsState()
    val participants by AppGraph.connection.participants.collectAsState()
    val isHost = AppGraph.connection.isHost
    val localId = AppGraph.connection.localParticipantId
    val history by RoomHistoryRepository.entries.collectAsState()

    val groupedHistory = remember(history) {
        history
            .groupBy { "${it.peerName ?: it.displayName}|${it.wasHost}" }
            .values
            .map { sessions ->
                val latest = sessions.maxByOrNull { it.lastConnectedAt } ?: sessions.first()
                latest to sessions.size
            }
            .sortedByDescending { it.first.lastConnectedAt }
    }

    var confirmClose by remember { mutableStateOf(false) }
    var reconnectEntry by remember { mutableStateOf<RoomHistoryEntry?>(null) }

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
                text = "Комнаты",
                style = MaterialTheme.typography.headlineMedium,
                fontWeight = FontWeight.Bold,
            )
            Text(
                text = "Локальная сеть, без интернета",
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
                        AppGraph.connection.setLocalReady(!(me?.ready ?: false))
                    },
                    onOpenWatch = onOpenWatch,
                    onOpenChat = onOpenChat,
                    onClose = { confirmClose = true },
                )
            }
        } else {
            item {
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    Button(
                        onClick = onCreateRoom,
                        modifier = Modifier.weight(1f).height(48.dp),
                    ) {
                        Text("Создать комнату")
                    }
                    FilledTonalButton(
                        onClick = onJoinRoom,
                        modifier = Modifier.weight(1f).height(48.dp),
                    ) {
                        Text("Присоединиться")
                    }
                }
            }
        }

        if (status == ConnectionStatus.RoomClosed || status == ConnectionStatus.Failed) {
            item {
                Card(
                    colors = CardDefaults.cardColors(
                        containerColor = MaterialTheme.colorScheme.errorContainer,
                    ),
                    shape = RoundedCornerShape(16.dp),
                ) {
                    Column(modifier = Modifier.padding(16.dp)) {
                        Text(
                            text = if (status == ConnectionStatus.RoomClosed) {
                                "Комната закрыта"
                            } else {
                                "Не удалось подключиться"
                            },
                            style = MaterialTheme.typography.titleMedium,
                        )
                        Text(
                            text = AppGraph.connection.error.value
                                ?: "Проверьте подключение и попробуйте снова.",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onErrorContainer,
                        )
                    }
                }
            }
        }

        item {
            TcSectionHeader(
                title = "Недавние комнаты",
                actionLabel = if (history.isNotEmpty()) "Очистить" else null,
                onAction = if (history.isNotEmpty()) {
                    { RoomHistoryRepository.clear() }
                } else {
                    null
                },
            )
        }

        if (history.isEmpty()) {
            item {
                Text(
                    text = "Здесь появятся комнаты, к которым вы подключались.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        } else {
            items(groupedHistory, key = { it.first.id }) { (entry, sessions) ->
                HistoryRow(
                    entry = entry,
                    sessions = sessions,
                    onClick = { reconnectEntry = entry },
                )
            }
        }

        item {
            Spacer(Modifier.height(8.dp))
            Text(
                text = "Нажмите на комнату, чтобы подключиться снова.",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }

    if (confirmClose) {
        AlertDialog(
            onDismissRequest = { confirmClose = false },
            title = { Text("Закрыть комнату?") },
            text = { Text("Участники потеряют соединение с вами.") },
            confirmButton = {
                TextButton(onClick = {
                    confirmClose = false
                    AppGraph.connection.closeRoom()
                }) { Text("Закрыть") }
            },
            dismissButton = {
                TextButton(onClick = { confirmClose = false }) { Text("Отмена") }
            },
        )
    }

    reconnectEntry?.let { entry ->
        AlertDialog(
            onDismissRequest = { reconnectEntry = null },
            title = { Text("Подключиться снова?") },
            text = {
                Text(
                    if (entry.wasHost) {
                        "Вы были ведущим комнаты «${entry.displayName}». Создайте новую комнату — старый QR уже недействителен."
                    } else {
                        "Повторное подключение к «${entry.peerName ?: entry.displayName}» выполнится вручную. Устройство должно быть в той же сети."
                    },
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    reconnectEntry = null
                    if (entry.wasHost) {
                        onCreateRoom()
                    } else {
                        AppGraph.connection.join(entry.toPayload())
                    }
                }) { Text(if (entry.wasHost) "Создать" else "Подключиться") }
            },
            dismissButton = {
                TextButton(onClick = { reconnectEntry = null }) { Text("Отмена") }
            },
        )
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
                        text = if (isHost) "Вы — ведущий" else "Вы — участник",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.primary,
                    )
                    Text(
                        text = peerName ?: "Ожидаем участника",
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
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            TcAvatar(
                                name = participant.name,
                                isHost = participant.isHost,
                                size = 32.dp,
                            )
                            Text(
                                text = participant.name,
                                modifier = Modifier.weight(1f),
                                style = MaterialTheme.typography.bodyMedium,
                            )
                            Text(
                                text = if (participant.ready) "Готов" else "Не готов",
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
                    Text(if (me?.ready == true) "Я не готов" else "Я готов")
                }
            }

            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (status == ConnectionStatus.Connected) {
                    Button(onClick = onOpenWatch) {
                        Icon(Icons.Filled.PlayArrow, contentDescription = null)
                        Text("Смотреть", modifier = Modifier.padding(start = 6.dp))
                    }
                    FilledTonalButton(onClick = onOpenChat) {
                        Text("Чат")
                    }
                }
                TextButton(onClick = onClose) { Text("Закрыть") }
            }
        }
    }
}

@Composable
private fun HistoryRow(entry: RoomHistoryEntry, sessions: Int, onClick: () -> Unit) {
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
                val role = if (entry.wasHost) "Вы были ведущим" else "Вы были гостем"
                val sessionsLabel = if (sessions > 1) " · $sessions сеанса" else ""
                Text(
                    text = "$role$sessionsLabel · ${formatRelativeTime(entry.lastConnectedAt)}",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Text("›", style = MaterialTheme.typography.titleLarge)
        }
    }
}
