@file:Suppress("FunctionNaming") // Верхний регистр для composable.

package dev.trainchat.ui.player

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Email
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.Person
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.trainchat.R
import dev.trainchat.connect.ConnectionStatus
import dev.trainchat.ui.theme.PlayerTopBarScrim

@Composable
internal fun PlayerTopBar(
    title: String,
    status: ConnectionStatus,
    participantCount: Int,
    // State, а не готовое значение: корень не должен читать тик синхронизации,
    // иначе 500-мс обновление снова пересобирало бы весь экран.
    syncError: State<Long?>,
    isHost: Boolean,
    mediaMismatch: Boolean,
    onBack: () -> Unit,
    onMenu: () -> Unit,
    onChat: () -> Unit,
    unread: Int,
    menuContent: @Composable () -> Unit,
    modifier: Modifier = Modifier,
    mediaInsufficient: Boolean = false,
    compactStatus: Boolean = false,
) {
    // Обычное val, а не делегат: локальный val даёт smart cast (значение
    // Long? проверяется на null ниже), у делегированного свойства его нет.
    val syncErrorMs = syncError.value
    val hasRoom = status != ConnectionStatus.Idle
    val syncLabel = when {
        status == ConnectionStatus.Connected && mediaMismatch ->
            stringResource(R.string.player_sync_media_mismatch)

        status == ConnectionStatus.Connected && mediaInsufficient ->
            stringResource(R.string.player_sync_media_checking)

        status == ConnectionStatus.Connected && !isHost && syncErrorMs == null ->
            // Якоря/смещения ещё нет: честно показываем, что данных нет,
            // вместо «Синхронно» при возможном расхождении.
            stringResource(R.string.player_sync_pending)

        status == ConnectionStatus.Connected -> stringResource(R.string.player_sync_ok)
        status == ConnectionStatus.Reconnecting ||
            status == ConnectionStatus.Connecting ||
            status == ConnectionStatus.Handshaking -> stringResource(R.string.player_sync_catching)

        else -> stringResource(R.string.common_no_connection)
    }
    Row(
        modifier = modifier
            .fillMaxWidth()
            // Стабильный контраст поверх светлых кадров видео и на обоих темах.
            .background(PlayerTopBarScrim)
            .padding(horizontal = 4.dp, vertical = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        TextButton(onClick = onBack) {
            Text(stringResource(R.string.common_back), color = Color.White)
        }
        Text(
            text = title,
            modifier = Modifier.weight(1f).semantics { contentDescription = title },
            style = MaterialTheme.typography.titleMedium,
            color = Color.White,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        if (hasRoom && participantCount > 0) {
            val participantsLabel = stringResource(R.string.player_participants_count, participantCount)
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.clearAndSetSemantics { contentDescription = participantsLabel },
            ) {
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
        }
        if (hasRoom) {
            val driftEligible = status == ConnectionStatus.Connected && !mediaMismatch && !mediaInsufficient
            val driftLabel = if (driftEligible && syncErrorMs != null) {
                val value = syncErrorMs
                val sign = if (value > 0) "+" else ""
                stringResource(R.string.player_sync_drift, syncLabel, sign, value)
            } else {
                syncLabel
            }
            val displayStatus = displayStatusLabel(compactStatus, mediaInsufficient, driftLabel)
            Text(
                text = displayStatus,
                style = MaterialTheme.typography.labelSmall,
                color = Color.White,
                modifier = Modifier
                    .widthIn(max = if (compactStatus) 84.dp else 160.dp)
                    .padding(horizontal = 4.dp)
                    .semantics { contentDescription = driftLabel },
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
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
        Box {
            IconButton(onClick = onMenu) {
                Icon(Icons.Filled.MoreVert, contentDescription = stringResource(R.string.common_more), tint = Color.White)
            }
            menuContent()
        }
    }
}

@Composable
private fun displayStatusLabel(
    compactStatus: Boolean,
    mediaInsufficient: Boolean,
    fullLabel: String,
): String = when {
    compactStatus && mediaInsufficient -> stringResource(R.string.player_sync_media_checking_short)
    else -> fullLabel
}
