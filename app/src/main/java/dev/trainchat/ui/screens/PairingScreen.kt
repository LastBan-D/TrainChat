package dev.trainchat.ui.screens

import android.Manifest
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import dev.trainchat.connect.ConnectionStatus
import dev.trainchat.crypto.PairingPayload
import dev.trainchat.di.AppGraph
import dev.trainchat.net.WifiPermissions
import dev.trainchat.ui.qr.QrCode
import dev.trainchat.ui.qr.QrScanner

private enum class PairingMode { Choose, Host, Guest }

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun PairingScreen(
    onBack: () -> Unit,
    onOpenChat: () -> Unit,
) {
    val context = LocalContext.current
    val connection = AppGraph.connection
    val status by connection.status.collectAsState()
    val peer by connection.peer.collectAsState()
    val error by connection.error.collectAsState()
    val payload by connection.pairing.collectAsState()
    val addresses by connection.localAddresses.collectAsState()
    val joinRequest by connection.joinRequest.collectAsState()

    var mode by remember { mutableStateOf(PairingMode.Choose) }
    var scanError by remember { mutableStateOf<String?>(null) }
    var joining by remember { mutableStateOf(false) }
    var manualIp by remember { mutableStateOf("") }
    var lastPayload by remember { mutableStateOf<PairingPayload?>(null) }
    var hostNotice by remember { mutableStateOf<String?>(null) }
    var wifiWarning by remember { mutableStateOf<String?>(null) }

    val cameraPermission = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { granted ->
        if (!granted) scanError = "Без доступа к камере QR не отсканировать"
    }

    val hostWifiPermission = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions(),
    ) { grants ->
        mode = PairingMode.Host
        if (grants.isNotEmpty() && grants.values.all { it }) {
            hostNotice = null
            connection.startHosting(createHotspot = true)
        } else {
            hostNotice = "Нет разрешения на Wi-Fi. Работаем в существующей сети."
            connection.startHosting(createHotspot = false)
        }
    }

    val guestWifiPermission = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions(),
    ) { grants ->
        wifiWarning = if (grants.isNotEmpty() && grants.values.any { !it }) {
            "Нет Nearby Wi-Fi: QR с точкой доступа не подключится автоматически"
        } else {
            null
        }
    }

    LaunchedEffect(mode) {
        if (mode == PairingMode.Guest) {
            cameraPermission.launch(Manifest.permission.CAMERA)
            if (!WifiPermissions.allGranted(context)) {
                guestWifiPermission.launch(WifiPermissions.required())
            }
        }
    }

    LaunchedEffect(status) {
        if (status == ConnectionStatus.Failed || status == ConnectionStatus.RoomClosed) {
            joining = false
        }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("Комната") },
                navigationIcon = { TextButton(onClick = onBack) { Text("Назад") } },
            )
        },
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .padding(horizontal = 20.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Spacer(Modifier.height(4.dp))

            when (mode) {
                PairingMode.Choose -> {
                    Card(modifier = Modifier.fillMaxWidth()) {
                        Column(modifier = Modifier.padding(16.dp)) {
                            Text(
                                text = "Как соединить телефоны",
                                style = MaterialTheme.typography.titleSmall,
                            )
                            Spacer(Modifier.height(6.dp))
                            Text(
                                text = "1. Первый телефон: «Создать комнату» — приложение " +
                                    "поднимет точку доступа и покажет QR.\n" +
                                    "2. Второй: «Присоединиться» и отсканируйте QR.\n" +
                                    "3. Если точка доступа недоступна, оба телефона могут " +
                                    "работать в уже существующей Wi-Fi-сети.",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }

                    Button(
                        onClick = {
                            mode = PairingMode.Host
                            hostNotice = null
                            if (WifiPermissions.allGranted(context)) {
                                connection.startHosting(createHotspot = true)
                            } else {
                                hostWifiPermission.launch(WifiPermissions.required())
                            }
                        },
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text("Создать комнату")
                    }
                    OutlinedButton(
                        onClick = { mode = PairingMode.Guest },
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text("Присоединиться по QR")
                    }
                }

                PairingMode.Host -> {
                    Text(
                        text = "Покажите этот код другу",
                        style = MaterialTheme.typography.titleMedium,
                    )
                    hostNotice?.let { notice ->
                        Text(
                            text = notice,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error,
                            textAlign = TextAlign.Center,
                        )
                    }
                    if (payload == null) {
                        Text(
                            text = "Готовим комнату…",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    payload?.let { data ->
                        QrCode(content = data.encode(), modifier = Modifier.size(260.dp))
                        Text(
                            text = "Ключ: ${data.fingerprint()}",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    if (status == ConnectionStatus.Failed) {
                        OutlinedButton(
                            onClick = {
                                hostNotice = "Точка доступа недоступна — общая Wi-Fi-сеть"
                                connection.startHosting(createHotspot = false)
                            },
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Text("Продолжить в общей сети")
                        }
                    }
                    if (addresses.isNotEmpty()) {
                        Text(
                            text = "Адрес в сети: ${addresses.joinToString(", ")}",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }

                PairingMode.Guest -> {
                    wifiWarning?.let { warning ->
                        Text(
                            text = warning,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error,
                            textAlign = TextAlign.Center,
                        )
                    }
                    if (joining) {
                        Text(
                            text = "Ищем телефон в сети…",
                            style = MaterialTheme.typography.titleMedium,
                        )
                    } else if (scanError != null) {
                        Text(
                            text = scanError.orEmpty(),
                            color = MaterialTheme.colorScheme.error,
                            textAlign = TextAlign.Center,
                        )
                    } else {
                        Box(modifier = Modifier.weight(1f).fillMaxWidth()) {
                            QrScanner(
                                onResult = { text ->
                                    joining = true
                                    val decoded = runCatching { PairingPayload.decode(text) }
                                    decoded
                                        .onSuccess {
                                            lastPayload = it
                                            connection.join(it)
                                        }
                                        .onFailure {
                                            scanError = it.message
                                            joining = false
                                        }
                                },
                            )
                        }
                    }
                }
            }

            Spacer(Modifier.height(4.dp))
            StatusLine(status = status, peerName = peer?.name, error = error)

            if (mode == PairingMode.Guest && lastPayload != null && status != ConnectionStatus.Connected) {
                Text(
                    text = "Ключ: ${lastPayload?.fingerprint()}",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                OutlinedTextField(
                    value = manualIp,
                    onValueChange = { manualIp = it },
                    label = { Text("Адрес хоста, например 192.168.43.1") },
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = true,
                )
                OutlinedButton(
                    onClick = {
                        lastPayload?.let { connection.joinAt(it, manualIp) }
                    },
                    enabled = manualIp.isNotBlank(),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text("Подключиться по адресу")
                }
            }

            if (status == ConnectionStatus.Connected) {
                Button(onClick = onOpenChat, modifier = Modifier.fillMaxWidth()) {
                    Text("Перейти в чат")
                }
            }

            if (status == ConnectionStatus.Failed && mode == PairingMode.Guest) {
                TextButton(onClick = {
                    scanError = null
                    val retryPayload = lastPayload
                    if (retryPayload != null) {
                        joining = true
                        connection.join(retryPayload)
                    } else {
                        joining = false
                    }
                }) {
                    Text(if (lastPayload != null) "Повторить подключение" else "Сканировать ещё раз")
                }
            }

            if (mode != PairingMode.Choose) {
                TextButton(onClick = {
                    connection.closeRoom()
                    mode = PairingMode.Choose
                    scanError = null
                    joining = false
                }) {
                    Text("Закрыть комнату")
                }
            }
        }
    }

    joinRequest?.let { request ->
        AlertDialog(
            onDismissRequest = { connection.approveJoin(false) },
            title = { Text("Подключиться?") },
            text = { Text("${request.peer.name} просит войти в комнату.") },
            confirmButton = {
                TextButton(onClick = { connection.approveJoin(true) }) {
                    Text("Пустить")
                }
            },
            dismissButton = {
                TextButton(onClick = { connection.approveJoin(false) }) {
                    Text("Отклонить")
                }
            },
        )
    }
}

@Composable
private fun StatusLine(
    status: ConnectionStatus,
    peerName: String?,
    error: String?,
) {
    val text = when (status) {
        ConnectionStatus.Idle -> "Комната не создана"
        ConnectionStatus.StartingHotspot -> "Создаём точку доступа…"
        ConnectionStatus.Hosting -> "Ждём гостя…"
        ConnectionStatus.WaitingApproval -> "Гость просит подключиться…"
        ConnectionStatus.Searching -> "Ищем телефон в сети…"
        ConnectionStatus.Connecting -> "Открываем соединение…"
        ConnectionStatus.Handshaking -> "Проверяем ключи…"
        ConnectionStatus.Connected -> "Подключено: ${peerName ?: "собеседник"}"
        ConnectionStatus.Reconnecting -> "Переподключение…"
        ConnectionStatus.RoomClosed -> "Ведущий закрыл комнату"
        ConnectionStatus.Failed -> "Ошибка: ${error ?: "не удалось подключиться"}"
    }

    Text(
        text = text,
        style = MaterialTheme.typography.bodyMedium,
        color = if (status == ConnectionStatus.Failed || status == ConnectionStatus.RoomClosed) {
            MaterialTheme.colorScheme.error
        } else {
            MaterialTheme.colorScheme.onSurfaceVariant
        },
        textAlign = TextAlign.Center,
    )
}
