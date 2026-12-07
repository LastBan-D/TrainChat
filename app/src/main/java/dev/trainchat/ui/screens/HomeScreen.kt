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
import androidx.compose.material.icons.automirrored.filled.List
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.trainchat.BuildConfig
import dev.trainchat.connect.ConnectionStatus
import dev.trainchat.di.AppGraph
import dev.trainchat.media.MovieLibrary
import dev.trainchat.ui.components.LocalNetworkHint
import dev.trainchat.ui.components.TcSectionHeader
import dev.trainchat.ui.components.TcStatusPill
import dev.trainchat.ui.components.connectionPresentation
import dev.trainchat.ui.util.formatDuration
import dev.trainchat.ui.util.formatFileSize

@Composable
fun HomeScreen(
    onCreateRoom: () -> Unit,
    onJoinRoom: () -> Unit,
    onLibrary: () -> Unit,
    onRooms: () -> Unit,
    onWatch: () -> Unit,
    onOpenChat: () -> Unit,
) {
    val status by AppGraph.connection.status.collectAsState()
    val peer by AppGraph.connection.peer.collectAsState()
    val participants by AppGraph.connection.participants.collectAsState()
    val unread by AppGraph.chat.unread.collectAsState()
    val movieUri by MovieLibrary.uri.collectAsState()
    val movieName by MovieLibrary.name.collectAsState()
    val movieInfo by MovieLibrary.info.collectAsState()
    val presentation = connectionPresentation(status, peer?.name)

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = androidx.compose.foundation.layout.PaddingValues(
            start = 16.dp,
            end = 16.dp,
            top = 12.dp,
            bottom = 32.dp,
        ),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        item {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "TrainChat",
                        style = MaterialTheme.typography.headlineMedium,
                        fontWeight = FontWeight.Bold,
                    )
                    Text(
                        text = "Кино рядом, без интернета",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    LocalNetworkHint()
                }
                TcStatusPill(status = status, peerName = peer?.name)
            }
        }

        item {
            HomeHeroCard(
                status = status,
                peerName = peer?.name,
                participantCount = participants.size,
                unread = unread,
                onCreateRoom = onCreateRoom,
                onJoinRoom = onJoinRoom,
                onRooms = onRooms,
                onWatch = onWatch,
                onOpenChat = onOpenChat,
            )
        }

        if (movieUri != null) {
            item {
                TcSectionHeader(
                    title = "Сейчас смотрите",
                    actionLabel = "В библиотеку",
                    onAction = onLibrary,
                )
            }
            item {
                Card(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable(onClick = onWatch),
                    shape = RoundedCornerShape(20.dp),
                    colors = CardDefaults.cardColors(
                        containerColor = MaterialTheme.colorScheme.surfaceVariant,
                    ),
                ) {
                    Row(
                        modifier = Modifier.padding(14.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        Box(
                            modifier = Modifier
                                .size(64.dp)
                                .clip(RoundedCornerShape(14.dp))
                                .background(MaterialTheme.colorScheme.primaryContainer),
                            contentAlignment = Alignment.Center,
                        ) {
                            Icon(
                                imageVector = Icons.Filled.PlayArrow,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.onPrimaryContainer,
                                modifier = Modifier.size(30.dp),
                            )
                        }
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = movieName ?: "Выбранный фильм",
                                style = MaterialTheme.typography.titleMedium,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                            )
                            val meta = listOfNotNull(
                                formatDuration(movieInfo?.durationMs),
                                formatFileSize(movieInfo?.sizeBytes),
                            ).joinToString(" · ")
                            if (meta.isNotBlank()) {
                                Text(
                                    text = meta,
                                    style = MaterialTheme.typography.labelMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                        Button(
                            onClick = onWatch,
                            modifier = Modifier.height(40.dp),
                        ) {
                            Text("Смотреть")
                        }
                    }
                }
            }
        } else {
            item {
                TcSectionHeader(title = "Библиотека")
            }
            item {
                Card(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable(onClick = onLibrary),
                    shape = RoundedCornerShape(20.dp),
                ) {
                    Row(
                        modifier = Modifier.padding(16.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Filled.List,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.primary,
                        )
                        Column(modifier = Modifier.weight(1f)) {
                            Text("Выберите фильм", style = MaterialTheme.typography.titleMedium)
                            Text(
                                "Файл должен быть на обоих устройствах",
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        Text("›", style = MaterialTheme.typography.headlineMedium)
                    }
                }
            }
        }

        item {
            TcSectionHeader(
                title = "Комната",
                actionLabel = "Открыть",
                onAction = onRooms,
            )
        }
        item {
            Card(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable(onClick = onRooms),
                shape = RoundedCornerShape(20.dp),
            ) {
                Row(
                    modifier = Modifier.padding(16.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Box(
                        modifier = Modifier
                            .size(10.dp)
                            .clip(CircleShape)
                            .background(presentation.color),
                    )
                    Column(modifier = Modifier.weight(1f)) {
                        Text(presentation.title, style = MaterialTheme.typography.titleMedium)
                        Text(
                            presentation.detail,
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    if (unread > 0) {
                        Text(
                            text = unread.toString(),
                            modifier = Modifier
                                .clip(CircleShape)
                                .background(MaterialTheme.colorScheme.primary)
                                .padding(horizontal = 8.dp, vertical = 2.dp),
                            color = MaterialTheme.colorScheme.onPrimary,
                            style = MaterialTheme.typography.labelMedium,
                        )
                    }
                }
            }
        }

        item {
            Spacer(Modifier.height(4.dp))
            Text(
                text = "v${BuildConfig.VERSION_NAME} · локальная сеть",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun HomeHeroCard(
    status: ConnectionStatus,
    peerName: String?,
    participantCount: Int,
    unread: Int,
    onCreateRoom: () -> Unit,
    onJoinRoom: () -> Unit,
    onRooms: () -> Unit,
    onWatch: () -> Unit,
    onOpenChat: () -> Unit,
) {
    val presentation = connectionPresentation(status, peerName)
    val isConnected = status == ConnectionStatus.Connected
    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(28.dp),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.primaryContainer,
        ),
    ) {
        Column(
            modifier = Modifier.padding(20.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Text(
                text = if (isConnected) "Комната открыта" else "Смотреть вместе",
                style = MaterialTheme.typography.titleLarge,
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colorScheme.onPrimaryContainer,
            )
            Text(
                text = if (isConnected && participantCount > 0) {
                    "Участников: $participantCount · ${presentation.detail}"
                } else {
                    presentation.detail
                },
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onPrimaryContainer.copy(alpha = 0.78f),
            )
            Spacer(Modifier.height(2.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                when {
                    isConnected -> {
                        Button(onClick = onWatch) { Text("Открыть просмотр") }
                        FilledTonalButton(onClick = onOpenChat) {
                            Text(if (unread > 0) "Чат · $unread" else "Чат")
                        }
                    }
                    status == ConnectionStatus.Idle -> {
                        Button(onClick = onCreateRoom) { Text("Создать комнату") }
                        FilledTonalButton(onClick = onJoinRoom) { Text("Присоединиться") }
                    }
                    else -> {
                        Button(onClick = onRooms) { Text("Открыть комнату") }
                    }
                }
            }
        }
    }
}
