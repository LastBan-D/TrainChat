package dev.trainchat.ui.screens

import android.content.Intent
import android.provider.Settings
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.core.net.toUri
import dev.trainchat.R
import dev.trainchat.connect.ConnectionFailureKind
import dev.trainchat.connect.ConnectionStatus
import dev.trainchat.di.UiWifiPermissions
import dev.trainchat.di.appGraph
import dev.trainchat.ui.components.TcScreenTopBar
import dev.trainchat.ui.components.TcStatusPill
import dev.trainchat.ui.create.CreateFailedCard
import dev.trainchat.ui.create.CreateGuestConnectedCard
import dev.trainchat.ui.create.CreateRoomQrCard
import dev.trainchat.ui.create.CreateWaitingApproval
import dev.trainchat.ui.util.SecureScreen

@Composable
fun CreateRoomScreen(onBack: () -> Unit) {
    // Экран показывает QR с PSK: без скриншотов и превью в списке задач.
    SecureScreen()
    val context = LocalContext.current
    val connection = appGraph.connection
    val status by connection.status.collectAsState()
    val payload by connection.pairing.collectAsState()
    val error by connection.error.collectAsState()
    val failure by connection.failure.collectAsState()
    val addresses by connection.localAddresses.collectAsState()
    var notice by remember { mutableStateOf<String?>(null) }
    var confirmClose by remember { mutableStateOf(false) }
    var confirmCloseRoom by remember { mutableStateOf(false) }
    // Survives rotation while the system Wi-Fi permission dialog is open.
    var pendingHotspot by rememberSaveable { mutableStateOf(false) }
    var showCode by remember { mutableStateOf(false) }
    val roomIsActive = payload != null || isHosting(status)
    // Текст ошибки фиксируем в composable: `context.getString` из колбэка
    // не учитывает смену конфигурации (LocalContextGetResourceValueCall).
    val noWifiPermissionText = stringResource(R.string.create_no_wifi_permission)

    val wifiPermission = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions(),
    ) { grants ->
        if (grants.isNotEmpty() && grants.values.all { it } && pendingHotspot) {
            notice = null
            connection.startHosting(createHotspot = true)
        } else {
            notice = noWifiPermissionText
        }
        pendingHotspot = false
    }

    fun startHotspot() {
        if (UiWifiPermissions.allGranted(context)) {
            connection.startHosting(createHotspot = true)
        } else {
            pendingHotspot = true
            wifiPermission.launch(UiWifiPermissions.required())
        }
    }

    fun openAppSettings() {
        try {
            context.startActivity(
                Intent(
                    Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                    "package:${context.packageName}".toUri(),
                ),
            )
        } catch (_: Exception) {
            // настройки недоступны
        }
    }

    fun requestBack() {
        if (roomIsActive) confirmClose = true else onBack()
    }

    BackHandler { requestBack() }

    Column(modifier = Modifier.fillMaxSize()) {
        TcScreenTopBar(title = stringResource(R.string.create_title), onBack = ::requestBack)
        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(16.dp, 8.dp, 16.dp, 32.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            item {
                Text(
                    text = stringResource(R.string.create_intro),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }

            if (status == ConnectionStatus.Failed || (status == ConnectionStatus.Idle && payload == null)) {
                createRoomStart(
                    notice = notice,
                    onHotspot = { startHotspot() },
                    onSharedNetwork = { connection.startHosting(createHotspot = false) },
                    onOpenSettings = { openAppSettings() },
                )
            }

            if (status == ConnectionStatus.StartingHotspot || status == ConnectionStatus.Hosting) {
                item {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.Center,
                    ) {
                        TcStatusPill(status = status)
                    }
                }
            }

            if (status == ConnectionStatus.WaitingApproval) {
                item { CreateWaitingApproval() }
            }

            // RoomClosed обрабатывает AppNavHost (toast + Home): здесь только Failed.
            if (status == ConnectionStatus.Failed) {
                item {
                    CreateFailedCard(
                        message = failure?.message
                            ?: stringResource(R.string.connection_failed_generic),
                        needsPermission = failure?.kind in setOf(
                            ConnectionFailureKind.PERMISSION,
                            ConnectionFailureKind.LOCATION_OFF,
                            ConnectionFailureKind.WIFI_OFF,
                        ),
                        onOpenSettings = { openAppSettings() },
                    )
                }
            }

            payload?.takeUnless { status == ConnectionStatus.Failed }?.let { data ->
                item {
                    CreateRoomQrCard(
                        payload = data,
                        addresses = addresses,
                        showCode = showCode,
                        onShowCodeChange = { showCode = it },
                    )
                }
            }

            if (status == ConnectionStatus.Connected) {
                item { CreateGuestConnectedCard(onOpenRoom = onBack) }
            }

            if (payload != null || status == ConnectionStatus.Hosting || status == ConnectionStatus.Connected) {
                item {
                    FilledTonalButton(
                        onClick = { confirmCloseRoom = true },
                        modifier = Modifier.fillMaxWidth().height(48.dp),
                    ) {
                        Text(stringResource(R.string.action_close_room))
                    }
                }
            }
        }
    }

    if (roomIsActive) {
        CreateRoomDialogs(
            confirmClose,
            confirmCloseRoom,
            onDismiss = {
                confirmClose = false
                confirmCloseRoom = false
            },
            onBack = onBack,
            onCloseRoom = { connection.closeRoom() },
        )
    }
}

@Composable
private fun CreateRoomDialogs(
    confirmClose: Boolean,
    confirmCloseRoom: Boolean,
    onDismiss: () -> Unit,
    onBack: () -> Unit,
    onCloseRoom: () -> Unit,
) {
    if (confirmClose) {
        AlertDialog(
            onDismissRequest = { onDismiss() },
            title = { Text(stringResource(R.string.common_leave_create_title)) },
            text = { Text(stringResource(R.string.common_leave_create_body)) },
            confirmButton = {
                TextButton(onClick = {
                    onDismiss()
                    onBack()
                }) { Text(stringResource(R.string.common_leave)) }
            },
            dismissButton = {
                TextButton(onClick = { onDismiss() }) { Text(stringResource(R.string.common_cancel)) }
            },
        )
    }

    if (confirmCloseRoom) {
        AlertDialog(
            onDismissRequest = { onDismiss() },
            title = { Text(stringResource(R.string.dialog_close_room_title)) },
            text = { Text(stringResource(R.string.dialog_close_room_message)) },
            confirmButton = {
                TextButton(onClick = {
                    onDismiss()
                    onCloseRoom()
                    onBack()
                }) { Text(stringResource(R.string.action_close_room)) }
            },
            dismissButton = {
                TextButton(onClick = { onDismiss() }) { Text(stringResource(R.string.common_cancel)) }
            },
        )
    }
}

private fun isHosting(status: ConnectionStatus): Boolean = status == ConnectionStatus.StartingHotspot ||
    status == ConnectionStatus.Hosting ||
    status == ConnectionStatus.WaitingApproval ||
    status == ConnectionStatus.Connected
