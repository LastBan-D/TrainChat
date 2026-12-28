package dev.trainchat.ui.components

import android.net.Uri
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.List
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.Person
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationBarItemDefaults
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import dev.trainchat.R
import dev.trainchat.connect.ConnectionStatus
import dev.trainchat.media.ThumbnailLoader
import dev.trainchat.ui.theme.LocalTcStatusColors

data class TcTab(
    val route: String,
    val label: Int,
    val icon: ImageVector,
)

val TcRootTabs = listOf(
    TcTab("home", R.string.common_home, Icons.Filled.Home),
    TcTab("library", R.string.common_library, Icons.AutoMirrored.Filled.List),
    TcTab("rooms", R.string.common_rooms, Icons.Filled.Person),
    TcTab("settings", R.string.common_settings, Icons.Filled.Settings),
)

@Composable
fun TcBottomNav(
    currentRoute: String?,
    onNavigate: (String) -> Unit,
) {
    val showLabels = LocalDensity.current.fontScale < 1.3f
    NavigationBar(
        containerColor = MaterialTheme.colorScheme.surface,
        tonalElevation = 3.dp,
    ) {
        TcRootTabs.forEach { tab ->
            val label = stringResource(tab.label)
            NavigationBarItem(
                selected = currentRoute == tab.route,
                onClick = { onNavigate(tab.route) },
                alwaysShowLabel = showLabels,
                icon = {
                    Icon(
                        imageVector = tab.icon,
                        contentDescription = label,
                    )
                },
                label = if (showLabels) ({ Text(label, maxLines = 2) }) else null,
                colors = NavigationBarItemDefaults.colors(
                    selectedIconColor = MaterialTheme.colorScheme.primary,
                    selectedTextColor = MaterialTheme.colorScheme.primary,
                    indicatorColor = MaterialTheme.colorScheme.primaryContainer,
                    unselectedIconColor = MaterialTheme.colorScheme.onSurfaceVariant,
                    unselectedTextColor = MaterialTheme.colorScheme.onSurfaceVariant,
                ),
            )
        }
    }
}

data class StatusPresentation(
    val title: String,
    val detail: String,
    val color: Color,
)

@Composable
fun connectionPresentation(
    status: ConnectionStatus,
    peerName: String? = null,
): StatusPresentation {
    val colors = LocalTcStatusColors.current
    return when (status) {
        ConnectionStatus.Idle -> StatusPresentation(
            stringResource(R.string.status_idle),
            stringResource(R.string.status_idle_detail),
            colors.idle,
        )
        ConnectionStatus.StartingHotspot -> StatusPresentation(
            stringResource(R.string.status_starting_hotspot),
            stringResource(R.string.status_starting_hotspot_detail),
            colors.waiting,
        )
        ConnectionStatus.Hosting -> StatusPresentation(
            stringResource(R.string.common_room_open),
            stringResource(R.string.status_hosting_detail),
            colors.waiting,
        )
        ConnectionStatus.WaitingApproval -> StatusPresentation(
            stringResource(R.string.status_waiting_approval),
            stringResource(R.string.status_waiting_approval_detail),
            colors.waiting,
        )
        ConnectionStatus.Searching -> StatusPresentation(
            stringResource(R.string.status_searching),
            stringResource(R.string.status_searching_detail),
            colors.waiting,
        )
        ConnectionStatus.Connecting -> StatusPresentation(
            stringResource(R.string.status_connecting),
            stringResource(R.string.status_connecting_detail),
            colors.waiting,
        )
        ConnectionStatus.Handshaking -> StatusPresentation(
            stringResource(R.string.status_handshaking),
            stringResource(R.string.status_handshaking_detail),
            colors.waiting,
        )
        ConnectionStatus.Connected -> StatusPresentation(
            stringResource(R.string.common_connected),
            if (peerName != null) stringResource(R.string.common_peer_name, peerName) else stringResource(R.string.status_connected_detail),
            colors.connected,
        )
        ConnectionStatus.Reconnecting -> StatusPresentation(
            stringResource(R.string.status_reconnecting),
            stringResource(R.string.status_reconnecting_detail),
            colors.warning,
        )
        ConnectionStatus.RoomClosed -> StatusPresentation(
            stringResource(R.string.status_room_closed),
            stringResource(R.string.status_room_closed_detail),
            colors.error,
        )
        ConnectionStatus.Failed -> StatusPresentation(
            stringResource(R.string.status_failed),
            stringResource(R.string.status_failed_detail),
            colors.error,
        )
    }
}

@Composable
fun TcStatusPill(
    status: ConnectionStatus,
    modifier: Modifier = Modifier,
    peerName: String? = null,
) {
    val presentation = connectionPresentation(status, peerName)
    Row(
        modifier = modifier
            .clip(CircleShape)
            .background(MaterialTheme.colorScheme.surfaceVariant)
            .padding(horizontal = 12.dp, vertical = 7.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Box(
            modifier = Modifier
                .size(8.dp)
                .clip(CircleShape)
                .background(presentation.color),
        )
        Text(
            text = presentation.title,
            style = MaterialTheme.typography.labelLarge,
            color = MaterialTheme.colorScheme.onSurface,
        )
    }
}

@Composable
fun TcSectionHeader(
    title: String,
    modifier: Modifier = Modifier,
    actionLabel: String? = null,
    onAction: (() -> Unit)? = null,
) {
    Row(
        modifier = modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = title,
            modifier = Modifier.weight(1f),
            style = MaterialTheme.typography.titleMedium,
            fontWeight = FontWeight.SemiBold,
        )
        if (actionLabel != null && onAction != null) {
            TextButton(onClick = onAction) {
                Text(actionLabel)
            }
        }
    }
}

@Composable
fun TcAvatar(
    name: String,
    modifier: Modifier = Modifier,
    size: Dp = 44.dp,
    isHost: Boolean = false,
) {
    val initial = name.trim().firstOrNull()?.uppercase() ?: "?"
    Box(
        modifier = modifier
            .size(size)
            .clip(CircleShape)
            .background(
                if (isHost) {
                    MaterialTheme.colorScheme.primary
                } else {
                    MaterialTheme.colorScheme.primaryContainer
                },
            ),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = initial,
            color = if (isHost) {
                MaterialTheme.colorScheme.onPrimary
            } else {
                MaterialTheme.colorScheme.onPrimaryContainer
            },
            style = MaterialTheme.typography.titleMedium,
            fontWeight = FontWeight.SemiBold,
        )
    }
}

@Composable
fun TcEmptyState(
    title: String,
    message: String,
    modifier: Modifier = Modifier,
    actionLabel: String? = null,
    onAction: (() -> Unit)? = null,
    compact: Boolean = false,
) {
    Column(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 24.dp, vertical = if (compact) 12.dp else 40.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        if (!compact) {
            Box(
                modifier = Modifier
                    .size(64.dp)
                    .clip(CircleShape)
                    .background(MaterialTheme.colorScheme.primaryContainer),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    imageVector = Icons.AutoMirrored.Filled.List,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onPrimaryContainer,
                    modifier = Modifier.size(28.dp),
                )
            }
        }
        Text(
            text = title,
            style = MaterialTheme.typography.titleMedium,
            textAlign = TextAlign.Center,
        )
        Text(
            text = message,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
        )
        if (actionLabel != null && onAction != null) {
            OutlinedButton(onClick = onAction) {
                Text(actionLabel)
            }
        }
    }
}

@Composable
fun TcLoadingState(
    message: String,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier = modifier
            .fillMaxWidth()
            .padding(32.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        CircularProgressIndicator(
            color = MaterialTheme.colorScheme.primary,
            modifier = Modifier.size(32.dp),
            strokeWidth = 3.dp,
        )
        Text(
            text = message,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Composable
fun TcScreenTopBar(
    title: String,
    modifier: Modifier = Modifier,
    onBack: (() -> Unit)? = null,
    actions: @Composable (() -> Unit)? = null,
) {
    Row(
        modifier = modifier
            .fillMaxWidth()
            .padding(start = 8.dp, end = 8.dp, top = 8.dp, bottom = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (onBack != null) {
            TextButton(onClick = onBack) {
                Text(stringResource(R.string.common_back))
            }
        }
        Text(
            text = title,
            modifier = Modifier
                .weight(1f)
                .padding(start = if (onBack == null) 8.dp else 0.dp),
            style = MaterialTheme.typography.titleLarge,
            fontWeight = FontWeight.SemiBold,
            maxLines = 1,
        )
        actions?.invoke()
    }
}

@Composable
fun MovieThumbnail(
    uri: Uri,
    modifier: Modifier = Modifier,
    contentDescription: String? = null,
    contentRevision: String? = null,
) {
    val context = LocalContext.current
    // Observe only this URI's invalidation counter: invalidating another movie
    // must not restart this thumbnail's load.
    val versionFlow = remember(uri) { ThumbnailLoader.version(uri) }
    val thumbnailVersion by versionFlow.collectAsState()
    val bitmap by produceState(
        initialValue = ThumbnailLoader.cached(uri, contentRevision),
        uri,
        contentRevision,
        thumbnailVersion,
    ) {
        // Always reload on key/version change: cache invalidation must not keep
        // displaying the previous bitmap captured in state.
        value = ThumbnailLoader.cached(uri, contentRevision)
        value = ThumbnailLoader.load(context, uri, contentRevision)
    }
    if (bitmap != null) {
        Image(
            bitmap = bitmap!!.asImageBitmap(),
            contentDescription = contentDescription,
            modifier = modifier,
            contentScale = ContentScale.Crop,
        )
    } else {
        Box(
            modifier = modifier.background(MaterialTheme.colorScheme.surfaceVariant),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                imageVector = Icons.AutoMirrored.Filled.List,
                contentDescription = contentDescription,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}
