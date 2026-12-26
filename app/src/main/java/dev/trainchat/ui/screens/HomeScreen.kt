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
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.List
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Person
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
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
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.trainchat.R
import dev.trainchat.connect.ConnectionStatus
import dev.trainchat.media.MovieSelectionStore
import dev.trainchat.ui.components.LocalNetworkHint
import dev.trainchat.ui.components.TcSectionHeader
import dev.trainchat.ui.components.connectionPresentation
import dev.trainchat.ui.state.HomeStateHolder
import dev.trainchat.ui.util.formatDuration
import dev.trainchat.ui.util.formatFileSize

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun HomeScreen(
    onCreateRoom: () -> Unit,
    onJoinRoom: () -> Unit,
    onLibrary: () -> Unit,
    onRooms: () -> Unit,
    onWatch: () -> Unit,
    onOpenChat: () -> Unit,
    onRestoreSession: () -> Unit,
    state: HomeStateHolder,
) {
    val status by state.connection.status.collectAsState()
    val peer by state.connection.peer.collectAsState()
    val participants by state.connection.participants.collectAsState()
    val unread by state.chat.unread.collectAsState()
    val movieUri by MovieSelectionStore.uri.collectAsState()
    val movieName by MovieSelectionStore.name.collectAsState()
    val movieInfo by MovieSelectionStore.info.collectAsState()
    var showStartSheet by remember { mutableStateOf(false) }
    // initAsync читает зашифрованный файл в IO: ждём flow, иначе кнопка
    // «Вернуться» может не появиться на первом кадре после старта.
    val lastSession by state.lastSession.collectAsState()
    val canRestore = remember(status, lastSession) {
        status == ConnectionStatus.Idle && state.hasSavedSession()
    }

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = androidx.compose.foundation.layout.PaddingValues(
            start = 16.dp,
            end = 16.dp,
            top = 4.dp,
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
                        text = stringResource(R.string.home_tagline),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    LocalNetworkHint()
                }
            }
        }

        item {
            HomeHeroCard(
                status = status,
                peerName = peer?.name,
                participantCount = participants.size,
                unread = unread,
                onStartTogether = { showStartSheet = true },
                onRooms = onRooms,
                onWatch = onWatch,
                onOpenChat = onOpenChat,
            )
        }

        if (canRestore) {
            item {
                TextButton(
                    onClick = onRestoreSession,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(stringResource(R.string.home_restore_session))
                }
            }
        }

        if (movieUri != null) {
            item {
                TcSectionHeader(
                    title = stringResource(R.string.home_now_watching),
                    actionLabel = stringResource(R.string.home_to_library),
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
                                text = movieName ?: stringResource(R.string.home_no_movie),
                                style = MaterialTheme.typography.titleMedium,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            val meta = listOfNotNull(
                                formatDuration(movieInfo?.durationMs, LocalResources.current.configuration.locales[0]),
                                formatFileSize(LocalResources.current, movieInfo?.sizeBytes),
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
                            Text(stringResource(R.string.common_watch))
                        }
                    }
                }
            }
        } else {
            item {
                TcSectionHeader(title = stringResource(R.string.common_library))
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
                            Text(stringResource(R.string.common_choose_movie), style = MaterialTheme.typography.titleMedium)
                            Text(
                                stringResource(R.string.home_file_on_both),
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        Text("›", modifier = Modifier.clearAndSetSemantics { }, style = MaterialTheme.typography.headlineMedium)
                    }
                }
            }
        }
    }

    if (showStartSheet) {
        ModalBottomSheet(onDismissRequest = { showStartSheet = false }) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 20.dp)
                    .padding(bottom = 28.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Text(
                    text = stringResource(R.string.common_watch_together),
                    style = MaterialTheme.typography.titleLarge,
                    fontWeight = FontWeight.SemiBold,
                )
                Text(
                    text = stringResource(R.string.home_start_sheet_hint),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Button(
                    onClick = {
                        showStartSheet = false
                        onCreateRoom()
                    },
                    modifier = Modifier.fillMaxWidth().height(52.dp),
                ) {
                    Icon(Icons.Filled.Add, contentDescription = null)
                    Spacer(Modifier.width(8.dp))
                    Text(stringResource(R.string.common_create_room))
                }
                OutlinedButton(
                    onClick = {
                        showStartSheet = false
                        onJoinRoom()
                    },
                    modifier = Modifier.fillMaxWidth().height(52.dp),
                ) {
                    Icon(Icons.Filled.Person, contentDescription = null)
                    Spacer(Modifier.width(8.dp))
                    Text(stringResource(R.string.common_join_room))
                }
            }
        }
    }
}

@Composable
private fun HomeHeroCard(
    status: ConnectionStatus,
    peerName: String?,
    participantCount: Int,
    unread: Int,
    onStartTogether: () -> Unit,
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
                text = if (isConnected) stringResource(R.string.common_room_open) else stringResource(R.string.common_watch_together),
                style = MaterialTheme.typography.titleLarge,
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colorScheme.onPrimaryContainer,
            )
            Text(
                text = when {
                    isConnected && peerName != null -> stringResource(R.string.common_peer_name, peerName)
                    isConnected && participantCount > 2 ->
                        stringResource(R.string.home_participants, participantCount, presentation.detail)
                    else -> presentation.detail
                },
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onPrimaryContainer.copy(alpha = 0.78f),
            )
            Spacer(Modifier.height(2.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                when {
                    isConnected -> {
                        Button(onClick = onWatch) { Text(stringResource(R.string.action_open_player)) }
                        FilledTonalButton(onClick = onOpenChat) {
                            Text(if (unread > 0) stringResource(R.string.common_chat_unread, unread) else stringResource(R.string.common_chat))
                        }
                    }
                    status == ConnectionStatus.Idle -> {
                        Button(onClick = onStartTogether) { Text(stringResource(R.string.common_start)) }
                    }
                    else -> {
                        Button(onClick = onRooms) { Text(stringResource(R.string.common_open_room)) }
                    }
                }
            }
        }
    }
}
