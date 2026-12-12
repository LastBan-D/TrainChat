package dev.trainchat.ui.screens

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.exclude
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.core.net.toUri
import dev.trainchat.connect.ConnectionFailureKind
import dev.trainchat.connect.ConnectionStatus
import dev.trainchat.crypto.PairingPayload
import dev.trainchat.di.AppGraph
import dev.trainchat.net.WifiPermissions
import dev.trainchat.ui.components.TcScreenTopBar
import dev.trainchat.ui.components.TcStatusPill
import dev.trainchat.ui.qr.QrScanner
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

@Composable
fun JoinRoomScreen(
    onBack: () -> Unit,
    onOpenChat: () -> Unit,
    onOpenWatch: () -> Unit,
) {
    val context = LocalContext.current
    val connection = AppGraph.connection
    val status by connection.status.collectAsState()
    val error by connection.error.collectAsState()
    val failure by connection.failure.collectAsState()
    val peer by connection.peer.collectAsState()

    val wifiGrantedInitially = WifiPermissions.allGranted(context)
    var wifiGranted by remember { mutableStateOf(wifiGrantedInitially) }
    var permissionResolved by remember { mutableStateOf(wifiGrantedInitially) }
    var cameraGranted by remember {
        mutableStateOf(
            ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) ==
                PackageManager.PERMISSION_GRANTED,
        )
    }

    var scanError by remember { mutableStateOf<String?>(null) }
    var manualIp by remember { mutableStateOf("") }
    var roomCode by remember { mutableStateOf("") }
    var showAdvanced by remember { mutableStateOf(false) }
    var lastPayload by remember { mutableStateOf<PairingPayload?>(null) }
    var scannerKey by remember { mutableIntStateOf(0) }
    val scrollScope = rememberCoroutineScope()
    val ipRequester = remember { BringIntoViewRequester() }
    val codeRequester = remember { BringIntoViewRequester() }

    // После появления клавиатуры поле нужно прокрутить в видимую область:
    // imePadding уменьшает вьюпорт, а фокус сам по себе не гарантирует,
    // что нижнее поле не останется под клавиатурой.
    fun Modifier.scrollIntoViewOnFocus(requester: BringIntoViewRequester): Modifier =
        bringIntoViewRequester(requester)
            .onFocusChanged { state ->
                if (state.isFocused) {
                    scrollScope.launch {
                        delay(250)
                        requester.bringIntoView()
                    }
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
            // настройки приложения недоступны на этой прошивке
        }
    }

    val cameraPermissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { granted ->
        cameraGranted = granted
        if (!granted) {
            scanError = "Без камеры QR не отсканировать. Подключитесь вручную или разрешите камеру."
        }
    }

    fun requestCameraIfNeeded() {
        if (!cameraGranted) cameraPermissionLauncher.launch(Manifest.permission.CAMERA)
    }

    val wifiPermissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions(),
    ) { grants ->
        val granted = grants.isNotEmpty() &&
            grants.values.all { it } &&
            WifiPermissions.allGranted(context)
        wifiGranted = granted
        permissionResolved = true
        if (granted) {
            scanError = null
            requestCameraIfNeeded()
        }
    }

    LaunchedEffect(Unit) {
        if (!wifiGranted) {
            wifiPermissionLauncher.launch(WifiPermissions.required())
        } else {
            requestCameraIfNeeded()
        }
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
    val permissionDenied = permissionResolved && !wifiGranted && !hasError
    val manualAddressAllowed = lastPayload?.hasWifi != true

    Column(
        modifier = Modifier
            .fillMaxSize()
            .windowInsetsPadding(WindowInsets.ime.exclude(WindowInsets.navigationBars)),
    ) {
        TcScreenTopBar(title = "Присоединиться", onBack = onBack)

        Column(
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp)
                .padding(bottom = 16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            if (status != ConnectionStatus.Idle) {
                Text(
                    text = "История чата хранится только для одной комнаты: " +
                        "при подключении к другой комнате история текущей будет заменена.",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.error,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
            if (status == ConnectionStatus.Connected) {
                Card(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(20.dp),
                    colors = CardDefaults.cardColors(
                        containerColor = MaterialTheme.colorScheme.primaryContainer,
                    ),
                ) {
                    Column(
                        modifier = Modifier.padding(18.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Text(
                            text = "Подключено",
                            style = MaterialTheme.typography.titleLarge,
                        )
                        Text(
                            text = peer?.name ?: "Собеседник",
                            style = MaterialTheme.typography.bodyMedium,
                        )
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Button(onClick = onOpenWatch) { Text("Смотреть") }
                            OutlinedButton(onClick = onOpenChat) { Text("Чат") }
                        }
                    }
                }
            } else {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.Center,
                ) {
                    TcStatusPill(status = status, peerName = peer?.name)
                }

                lastPayload?.let { payload ->
                    Text(
                        text = if (payload.hasWifi) {
                            "Комната с локальной точкой доступа Wi-Fi"
                        } else {
                            "Общая Wi-Fi-сеть"
                        },
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        textAlign = TextAlign.Center,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }

                if (connecting) {
                    Text(
                        text = when (status) {
                            ConnectionStatus.Reconnecting -> "Восстанавливаем соединение…"
                            else -> "Ищем устройство и подключаемся…"
                        },
                        style = MaterialTheme.typography.titleMedium,
                        textAlign = TextAlign.Center,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Text(
                        text = "Если система спросит подключение к Wi-Fi, подтвердите его.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        textAlign = TextAlign.Center,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }

                if (permissionDenied) {
                    Card(
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(20.dp),
                        colors = CardDefaults.cardColors(
                            containerColor = MaterialTheme.colorScheme.errorContainer,
                        ),
                    ) {
                        Column(
                            modifier = Modifier.padding(16.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Text(
                                text = "Нужен доступ к Wi-Fi",
                                style = MaterialTheme.typography.titleMedium,
                            )
                            Text(
                                text = "Приложение подключается к локальной сети через Nearby Wi-Fi. " +
                                    "Без разрешения гость не сможет войти в комнату.",
                                style = MaterialTheme.typography.bodyMedium,
                            )
                            Button(
                                onClick = {
                                    permissionResolved = false
                                    wifiPermissionLauncher.launch(WifiPermissions.required())
                                },
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                Text("Разрешить")
                            }
                            OutlinedButton(
                                onClick = { openAppSettings() },
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                Text("Открыть настройки")
                            }
                        }
                    }
                }

                if (!connecting && !hasError && !permissionDenied && !permissionResolved) {
                    Text(
                        text = "Проверяем разрешения…",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        textAlign = TextAlign.Center,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }

                if (!connecting && !hasError && !permissionDenied && permissionResolved &&
                    wifiGranted && cameraGranted
                ) {
                    Text(
                        text = "Наведите камеру на QR-код ведущего",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        textAlign = TextAlign.Center,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Card(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(340.dp),
                        shape = RoundedCornerShape(24.dp),
                    ) {
                        Box(modifier = Modifier.fillMaxSize()) {
                            key(scannerKey) {
                                QrScanner(
                                    onResult = { text ->
                                        val decoded = runCatching { PairingPayload.decode(text) }
                                        decoded
                                            .onSuccess {
                                                lastPayload = it
                                                scanError = null
                                                connection.join(it)
                                            }
                                            .onFailure {
                                                scanError = it.message
                                                scannerKey++
                                            }
                                    },
                                )
                            }
                        }
                    }
                }

                scanError?.let {
                    Text(
                        text = it,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                        textAlign = TextAlign.Center,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }

                if (hasError) {
                    val message = failure?.message ?: error ?: "Не удалось подключиться"
                    val needsPermission = failure?.kind in setOf(
                        ConnectionFailureKind.PERMISSION,
                        ConnectionFailureKind.LOCATION_OFF,
                        ConnectionFailureKind.WIFI_OFF,
                    )
                    Card(
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(20.dp),
                        colors = CardDefaults.cardColors(
                            containerColor = MaterialTheme.colorScheme.errorContainer,
                        ),
                    ) {
                        Column(
                            modifier = Modifier.padding(16.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Text(
                                text = message,
                                style = MaterialTheme.typography.bodyMedium,
                                textAlign = TextAlign.Center,
                                modifier = Modifier.fillMaxWidth(),
                            )
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                if (needsPermission) {
                                    Button(
                                        onClick = { openAppSettings() },
                                        modifier = Modifier.weight(1f),
                                    ) {
                                        Text("Настройки")
                                    }
                                }
                                TextButton(
                                    onClick = {
                                        scanError = null
                                        if (!WifiPermissions.allGranted(context)) {
                                            permissionResolved = false
                                            wifiPermissionLauncher.launch(WifiPermissions.required())
                                        } else {
                                            lastPayload?.let { connection.join(it) }
                                        }
                                    },
                                    enabled = lastPayload != null,
                                    modifier = Modifier.weight(1f),
                                ) {
                                    Text("Повторить")
                                }
                            }
                        }
                    }
                }

                TextButton(
                    onClick = { showAdvanced = !showAdvanced },
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(
                        if (showAdvanced) {
                            "Скрыть дополнительные способы"
                        } else {
                            "Другие способы подключения"
                        },
                    )
                }

                if (showAdvanced) {
                    // Та же схема валидации, что у кнопок ниже: поле красным,
                    // кнопка заблокирована, пока адрес не стал валидным.
                    val manualIpInvalid =
                        manualIp.isNotBlank() && !PairingPayload.isValidManualHost(manualIp)
                    OutlinedTextField(
                        value = manualIp,
                        onValueChange = { manualIp = it },
                        modifier = Modifier
                            .fillMaxWidth()
                            .scrollIntoViewOnFocus(ipRequester),
                        label = { Text("Адрес хоста, например 192.168.43.1") },
                        enabled = manualAddressAllowed,
                        isError = manualIpInvalid,
                        singleLine = true,
                        shape = RoundedCornerShape(16.dp),
                    )
                    if (manualIpInvalid) {
                        Text(
                            text = "Некорректный адрес: IPv4/IPv6 (192.168.43.1) или имя (raspberrypi.local)",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error,
                            textAlign = TextAlign.Center,
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                    OutlinedButton(
                        onClick = {
                            lastPayload?.let { connection.joinAt(it, manualIp) }
                        },
                        enabled = manualIp.isNotBlank() && !manualIpInvalid &&
                            lastPayload != null &&
                            manualAddressAllowed,
                        modifier = Modifier.fillMaxWidth().height(48.dp),
                    ) {
                        Text("Подключиться по адресу")
                    }
                    Text(
                        text = if (manualAddressAllowed) {
                            "Адрес нужен, если хост в общей Wi-Fi-сети, а поиск не сработал."
                        } else {
                            "Для комнаты с точкой доступа подключитесь по QR — адрес без сети Wi-Fi не поможет."
                        },
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )

                    Text(
                        text = "Нет камеры? Вставьте код комнаты с экрана ведущего.",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    OutlinedTextField(
                        value = roomCode,
                        onValueChange = { roomCode = it },
                        modifier = Modifier
                            .fillMaxWidth()
                            .scrollIntoViewOnFocus(codeRequester),
                        label = { Text("Код комнаты") },
                        singleLine = true,
                        shape = RoundedCornerShape(16.dp),
                    )
                    OutlinedButton(
                        onClick = {
                            val decoded = runCatching { PairingPayload.decode(roomCode.trim()) }
                            decoded
                                .onSuccess {
                                    lastPayload = it
                                    scanError = null
                                    connection.join(it)
                                }
                                .onFailure {
                                    scanError = "Код комнаты не распознан"
                                }
                        },
                        enabled = roomCode.isNotBlank(),
                        modifier = Modifier.fillMaxWidth().height(48.dp),
                    ) {
                        Text("Подключиться по коду")
                    }
                }
            }
        }
    }
}
