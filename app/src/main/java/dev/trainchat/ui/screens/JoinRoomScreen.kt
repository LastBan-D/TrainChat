package dev.trainchat.ui.screens

import android.Manifest
import android.content.pm.PackageManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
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
import dev.trainchat.net.WifiPermissions
import dev.trainchat.ui.components.TcScreenTopBar
import dev.trainchat.ui.components.TcStatusPill
import dev.trainchat.ui.qr.QrScanner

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
    val peer by connection.peer.collectAsState()

    var joining by remember { mutableStateOf(false) }
    var scanError by remember { mutableStateOf<String?>(null) }
    var manualIp by remember { mutableStateOf("") }
    var lastPayload by remember { mutableStateOf<PairingPayload?>(null) }
    var scannerKey by remember { mutableIntStateOf(0) }
    var cameraGranted by remember {
        mutableStateOf(
            ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) ==
                PackageManager.PERMISSION_GRANTED,
        )
    }

    val cameraPermission = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { granted ->
        cameraGranted = granted
        if (!granted) scanError = "Без камеры QR не отсканировать. Введите адрес вручную."
    }

    val wifiPermission = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions(),
    ) { grants ->
        if (grants.isNotEmpty() && grants.values.any { !it }) {
            scanError = "Нет Nearby Wi-Fi: автоматическое подключение к точке доступа недоступно."
        }
    }

    LaunchedEffect(Unit) {
        if (!cameraGranted) cameraPermission.launch(Manifest.permission.CAMERA)
        if (!WifiPermissions.allGranted(context)) {
            wifiPermission.launch(WifiPermissions.required())
        }
    }

    LaunchedEffect(status) {
        if (status == ConnectionStatus.Failed || status == ConnectionStatus.RoomClosed) {
            joining = false
        }
    }

    Column(modifier = Modifier.fillMaxSize()) {
        TcScreenTopBar(title = "Присоединиться", onBack = onBack)

        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(horizontal = 16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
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

                if (joining) {
                    Text(
                        text = "Ищем устройство и подключаемся…",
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
                } else if (cameraGranted) {
                    Card(
                        modifier = Modifier
                            .fillMaxWidth()
                            .weight(1f),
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
                                                joining = true
                                                scanError = null
                                                connection.join(it)
                                            }
                                            .onFailure {
                                                scanError = it.message
                                                joining = false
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

                if (status == ConnectionStatus.Failed || status == ConnectionStatus.RoomClosed) {
                    Text(
                        text = error ?: "Не удалось подключиться",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.error,
                        textAlign = TextAlign.Center,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    TextButton(onClick = {
                        scanError = null
                        lastPayload?.let {
                            joining = true
                            connection.join(it)
                        }
                    }, enabled = lastPayload != null) {
                        Text("Повторить")
                    }
                }

                OutlinedTextField(
                    value = manualIp,
                    onValueChange = { manualIp = it },
                    modifier = Modifier.fillMaxWidth(),
                    label = { Text("Адрес хоста, например 192.168.43.1") },
                    singleLine = true,
                    shape = RoundedCornerShape(16.dp),
                )
                OutlinedButton(
                    onClick = {
                        lastPayload?.let {
                            joining = true
                            connection.joinAt(it, manualIp)
                        }
                    },
                    enabled = manualIp.isNotBlank() && lastPayload != null,
                    modifier = Modifier.fillMaxWidth().height(48.dp),
                ) {
                    Text("Подключиться по адресу")
                }
                Text(
                    text = "Адрес нужен, если QR уже отсканирован, но автоматический поиск не сработал.",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}
