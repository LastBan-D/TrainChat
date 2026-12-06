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
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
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
    val connection = AppGraph.connection
    val status by connection.status.collectAsState()
    val peer by connection.peer.collectAsState()
    val error by connection.error.collectAsState()

    var mode by remember { mutableStateOf(PairingMode.Choose) }
    var payload by remember { mutableStateOf<PairingPayload?>(null) }
    var scanError by remember { mutableStateOf<String?>(null) }
    var joining by remember { mutableStateOf(false) }

    val cameraPermission = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { granted ->
        if (!granted) scanError = "Без доступа к камере QR не отсканировать"
    }

    LaunchedEffect(mode) {
        when (mode) {
            PairingMode.Host -> payload = connection.startHosting()
            PairingMode.Guest -> cameraPermission.launch(Manifest.permission.CAMERA)
            PairingMode.Choose -> Unit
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
                        onClick = { mode = PairingMode.Host },
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text("Создать комнату")
                    }
                    Button(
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
                    payload?.let { data ->
                        QrCode(
                            content = data.encode(),
                            modifier = Modifier.size(260.dp),
                        )
                    }
                    Text(
                        text = "Пока показывается QR, телефон виден по Bluetooth. " +
                            "После подключения видимость выключится.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        textAlign = TextAlign.Center,
                    )
                }

                PairingMode.Guest -> {
                    if (joining) {
                        Text(
                            text = "Сканируем…",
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
                                        .onFailure { scanError = it.message }
                                    if (decoded.isFailure) joining = false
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
                    payload = null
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
        ConnectionStatus.Searching -> "Ищем телефон друга…"
        ConnectionStatus.Connecting -> "Подключаемся…"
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
