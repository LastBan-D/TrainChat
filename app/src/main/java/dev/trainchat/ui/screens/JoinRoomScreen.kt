package dev.trainchat.ui.screens

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.exclude
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import dev.trainchat.R
import dev.trainchat.connect.ConnectionFailureKind
import dev.trainchat.connect.ConnectionStatus
import dev.trainchat.crypto.PairingPayload
import dev.trainchat.net.WifiPermissions
import dev.trainchat.ui.components.TcScreenTopBar
import dev.trainchat.ui.components.TcStatusPill
import dev.trainchat.ui.join.JoinCameraDeniedCard
import dev.trainchat.ui.join.JoinCheckingPermissions
import dev.trainchat.ui.join.JoinConnectedCard
import dev.trainchat.ui.join.JoinConnecting
import dev.trainchat.ui.join.JoinErrorCard
import dev.trainchat.ui.join.JoinHistoryWarning
import dev.trainchat.ui.join.JoinNetworkLabel
import dev.trainchat.ui.join.JoinPermissionDeniedCard
import dev.trainchat.ui.join.JoinQrSection
import dev.trainchat.ui.join.JoinScanError
import dev.trainchat.ui.join.ManualAddressForm
import dev.trainchat.ui.join.RoomCodeForm
import dev.trainchat.ui.join.rememberJoinPermissionState
import dev.trainchat.ui.state.JoinStateHolder
import dev.trainchat.ui.util.SecureScreen
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

@Suppress("ComplexCondition", "CyclomaticComplexMethod", "LongMethod", "FunctionNaming")
@Composable
fun JoinRoomScreen(
    onBack: () -> Unit,
    onOpenChat: () -> Unit,
    onOpenWatch: () -> Unit,
    state: JoinStateHolder,
) {
    SecureScreen(disableAutofill = true)
    val connection = state.connection
    val context = LocalContext.current
    val status by connection.status.collectAsState()
    val error by connection.error.collectAsState()
    val failure by connection.failure.collectAsState()
    val peer by connection.peer.collectAsState()

    var scanError by rememberSaveable { mutableStateOf<String?>(null) }
    var manualIp by rememberSaveable { mutableStateOf("") }
    // Код комнаты и payload содержат PSK: только remember, не rememberSaveable —
    // saved-state Bundle система может записать на диск, и секрет переживёт процесс.
    var roomCode by remember { mutableStateOf("") }
    var showAdvanced by rememberSaveable { mutableStateOf(false) }
    var lastPayload by remember { mutableStateOf<PairingPayload?>(null) }
    // After rotation the remember-only payload is gone, but ConnectionManager
    // keeps the current one (without writing PSK into saved state). Use that
    // fallback only while the current entry attempt is active or failed, never
    // for a closed/idle room from a previous session.
    val connectionPayload by connection.lastPayload.collectAsState()
    val attemptActive = status != ConnectionStatus.Idle && status != ConnectionStatus.RoomClosed
    val currentPayload = (lastPayload ?: connectionPayload).takeIf { attemptActive }
    LaunchedEffect(status) {
        if (status == ConnectionStatus.RoomClosed) lastPayload = null
    }
    var scannerKey by rememberSaveable { mutableIntStateOf(0) }
    val scrollScope = rememberCoroutineScope()
    val ipRequester = remember { BringIntoViewRequester() }
    val codeRequester = remember { BringIntoViewRequester() }

    // После появления клавиатуры поле нужно прокрутить в видимую область:
    // imePadding уменьшает вьюпорт, а фокус сам по себе не гарантирует,
    // что нижнее поле не останется под клавиатурой.
    fun Modifier.scrollIntoViewOnFocus(requester: BringIntoViewRequester): Modifier = bringIntoViewRequester(requester)
        .onFocusChanged { state ->
            if (state.isFocused) {
                scrollScope.launch {
                    delay(250)
                    requester.bringIntoView()
                }
            }
        }

    // Строки для колбэков запрашиваем в composable: `context.getString`
    // внутри лямбды не реагирует на смену конфигурации
    // (LocalContextGetResourceValueCall).
    val cameraDeniedText = stringResource(R.string.join_camera_denied)
    val cameraUnavailableText = stringResource(R.string.join_camera_unavailable)
    val badCodeText = stringResource(R.string.join_bad_code)

    val permissions = rememberJoinPermissionState(
        onCameraDenied = {
            scanError = cameraDeniedText
            showAdvanced = true
        },
        onWifiGranted = { scanError = null },
    )
    LaunchedEffect(permissions.cameraDenied) {
        if (permissions.cameraDenied) showAdvanced = true
    }

    val connecting = status in setOf(
        ConnectionStatus.StartingHotspot,
        ConnectionStatus.Searching,
        ConnectionStatus.Connecting,
        ConnectionStatus.Handshaking,
        ConnectionStatus.Reconnecting,
    )
    // RoomClosed здесь не обрабатываем: AppNavHost показывает toast и сразу
    // уводит на Home, поэтому карточка ошибки — только для Failed.
    val hasError = status == ConnectionStatus.Failed
    val permissionDenied = permissions.permissionResolved && !permissions.wifiGranted && !hasError
    val manualAddressAllowed = currentPayload?.hasWifi != true

    Column(
        modifier = Modifier
            .fillMaxSize()
            .windowInsetsPadding(WindowInsets.ime.exclude(WindowInsets.navigationBars)),
    ) {
        TcScreenTopBar(title = stringResource(R.string.common_join_room), onBack = onBack)

        Column(
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp)
                .padding(bottom = 16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            if (status != ConnectionStatus.Idle) {
                JoinHistoryWarning()
            }
            if (status == ConnectionStatus.Connected) {
                JoinConnectedCard(
                    peerName = peer?.name,
                    onOpenWatch = onOpenWatch,
                    onOpenChat = onOpenChat,
                )
            } else {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.Center,
                ) {
                    TcStatusPill(status = status, peerName = peer?.name)
                }

                currentPayload?.let { payload ->
                    JoinNetworkLabel(hasWifi = payload.hasWifi)
                }

                if (connecting) {
                    JoinConnecting(status)
                }

                if (permissionDenied) {
                    JoinPermissionDeniedCard(
                        onAllow = { permissions.requestWifi() },
                        onOpenSettings = permissions.openAppSettings,
                    )
                }

                if (permissions.cameraDenied && permissions.wifiGranted) {
                    JoinCameraDeniedCard(
                        onAllow = permissions.requestCamera,
                        onOpenSettings = permissions.openAppSettings,
                    )
                }

                if (!connecting && !hasError && !permissionDenied && !permissions.permissionResolved) {
                    JoinCheckingPermissions()
                }

                if (!connecting &&
                    !hasError &&
                    !permissionDenied &&
                    permissions.permissionResolved &&
                    permissions.wifiGranted &&
                    permissions.cameraGranted
                ) {
                    JoinQrSection(
                        scannerKey = scannerKey,
                        onDecoded = { payload ->
                            lastPayload = payload
                            scanError = null
                            connection.join(payload)
                        },
                        onError = { message ->
                            scanError = message ?: badCodeText
                            scannerKey++
                        },
                        onCameraError = {
                            scanError = cameraUnavailableText
                            showAdvanced = true
                        },
                    )
                }

                scanError?.let { JoinScanError(it) }

                if (hasError) {
                    val message = failure?.message
                        ?: stringResource(R.string.connection_failed_generic)
                    val needsPermission = failure?.kind in setOf(
                        ConnectionFailureKind.PERMISSION,
                        ConnectionFailureKind.LOCATION_OFF,
                        ConnectionFailureKind.WIFI_OFF,
                    )
                    JoinErrorCard(
                        message = message,
                        needsPermission = needsPermission,
                        retryEnabled = currentPayload != null,
                        onOpenSettings = permissions.openAppSettings,
                        onRetry = {
                            scanError = null
                            // Проверяем разрешение вживую: пользователь мог выдать
                            // Wi-Fi в настройках, пока экран не пересоздавался.
                            if (!WifiPermissions.allGranted(context)) {
                                permissions.requestWifi()
                            } else {
                                currentPayload?.let { connection.join(it) }
                            }
                        },
                    )
                }

                TextButton(
                    onClick = { showAdvanced = !showAdvanced },
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(
                        if (showAdvanced) {
                            stringResource(R.string.join_hide_advanced)
                        } else {
                            stringResource(R.string.join_show_advanced)
                        },
                    )
                }

                if (showAdvanced) {
                    ManualAddressForm(
                        manualIp = manualIp,
                        manualAddressAllowed = manualAddressAllowed,
                        hasPayload = currentPayload != null,
                        fieldModifier = Modifier.scrollIntoViewOnFocus(ipRequester),
                        onChange = { manualIp = it },
                        onJoin = { currentPayload?.let { connection.joinAt(it, manualIp) } },
                    )
                    RoomCodeForm(
                        roomCode = roomCode,
                        fieldModifier = Modifier.scrollIntoViewOnFocus(codeRequester),
                        onChange = { roomCode = it },
                        onJoin = {
                            runCatching { PairingPayload.decode(roomCode.trim()) }
                                .onSuccess {
                                    lastPayload = it
                                    scanError = null
                                    connection.join(it)
                                }
                                .onFailure { scanError = badCodeText }
                        },
                    )
                }
            }
        }
    }
}
