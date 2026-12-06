package dev.trainchat.ui.screens

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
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
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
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
import androidx.core.content.ContextCompat
import dev.trainchat.connect.ConnectionStatus
import dev.trainchat.crypto.PairingPayload
import dev.trainchat.di.AppGraph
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

    var mode by remember { mutableStateOf(PairingMode.Choose) }
    var scanError by remember { mutableStateOf<String?>(null) }
    var joining by remember { mutableStateOf(false) }
    var pendingAction by remember { mutableStateOf<(() -> Unit)?>(null) }

    val wifiPermission = remember { requiredWifiPermission() }
    val cameraPermission = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { granted ->
        if (!granted) scanError = "Без доступа к камере QR не отсканировать"
    }

    val wifiPermissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { granted ->
        if (granted) {
            pendingAction?.invoke()
        } else {
            scanError = "Без доступа к Wi-Fi подключение невозможно"
        }
        pendingAction = null
    }

    LaunchedEffect(mode) {
        when (mode) {
            PairingMode.Guest -> cameraPermission.launch(Manifest.permission.CAMERA)
            PairingMode.Host -> Unit
            PairingMode.Choose -> Unit
        }
    }

    fun withWifiPermission(action: () -> Unit) {
        if (ContextCompat.checkSelfPermission(context, wifiPermission) == PackageManager.PERMISSION_GRANTED) {
            action()
        } else {
            pendingAction = action
            wifiPermissionLauncher.launch(wifiPermission)
        }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("Комната") },
                navigationIcon = {
                    TextButton(onClick = onBack) { Text("Назад") }
                },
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
                    Text(
                        text = "Как подключиться?",
                        style = MaterialTheme.typography.titleMedium,
                    )
                    Button(
                        onClick = {
                            withWifiPermission {
                                mode = PairingMode.Host
                                connection.startHosting()
                            }
                        },
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text("Создать комнату")
                    }
                    Button(
                        onClick = {
                            withWifiPermission {
                                mode = PairingMode.Guest
                            }
                        },
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text("Присоединиться по QR")
                    }
                    Text(
                        text = "Один телефон создаёт локальную сеть, второй подключается " +
                            "к ней по QR-коду. Интернет не нужен.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        textAlign = TextAlign.Center,
                    )
                }

                PairingMode.Host -> {
                    Text(
                        text = "Покажите этот код другу",
                        style = MaterialTheme.typography.titleMedium,
                    )
                    if (payload == null && status == ConnectionStatus.Hosting) {
                        Text(
                            text = "Поднимаем точку доступа…",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    payload?.let { data ->
                        QrCode(
                            content = data.encode(),
                            modifier = Modifier.size(260.dp),
                        )
                    }
                }

                PairingMode.Guest -> {
                    if (joining) {
                        Text(
                            text = "Подключаемся…",
                            style = MaterialTheme.typography.titleMedium,
                        )
                    } else if (scanError != null) {
                        Text(
                            text = scanError.orEmpty(),
                            color = MaterialTheme.colorScheme.error,
                            textAlign = TextAlign.Center,
                        )
                    } else {
                        Box(
                            modifier = Modifier
                                .weight(1f)
                                .fillMaxWidth(),
                        ) {
                            QrScanner(
                                onResult = { text ->
                                    joining = true
                                    val decoded = runCatching { PairingPayload.decode(text) }
                                    decoded
                                        .onSuccess { connection.join(it) }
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

            if (status == ConnectionStatus.Connected) {
                Button(onClick = onOpenChat, modifier = Modifier.fillMaxWidth()) {
                    Text("Перейти в чат")
                }
            }

            if (mode != PairingMode.Choose) {
                TextButton(onClick = {
                    connection.disconnect()
                    mode = PairingMode.Choose
                    scanError = null
                    joining = false
                }) {
                    Text("Отменить")
                }
            }
        }
    }
}

@Composable
private fun StatusLine(
    status: ConnectionStatus,
    peerName: String?,
    error: String?,
) {
    val text = when (status) {
        ConnectionStatus.Idle -> "Не подключено"
        ConnectionStatus.Hosting -> "Ждём гостя…"
        ConnectionStatus.Searching -> "Подключаемся к сети хоста…"
        ConnectionStatus.Connecting -> "Открываем соединение…"
        ConnectionStatus.Handshaking -> "Проверяем ключи…"
        ConnectionStatus.Connected -> "Подключено: ${peerName ?: "собеседник"}"
        ConnectionStatus.Failed -> "Ошибка: ${error ?: "не удалось подключиться"}"
    }

    Text(
        text = text,
        style = MaterialTheme.typography.bodyMedium,
        color = if (status == ConnectionStatus.Failed) {
            MaterialTheme.colorScheme.error
        } else {
            MaterialTheme.colorScheme.onSurfaceVariant
        },
        textAlign = TextAlign.Center,
    )
}

private fun requiredWifiPermission(): String =
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        Manifest.permission.NEARBY_WIFI_DEVICES
    } else {
        Manifest.permission.ACCESS_FINE_LOCATION
    }
