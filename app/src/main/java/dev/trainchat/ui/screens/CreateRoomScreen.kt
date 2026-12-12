package dev.trainchat.ui.screens

import android.Manifest
import android.content.Intent
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.MaterialTheme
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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.core.net.toUri
import dev.trainchat.connect.ConnectionFailureKind
import dev.trainchat.connect.ConnectionStatus
import dev.trainchat.di.AppGraph
import dev.trainchat.net.WifiPermissions
import dev.trainchat.ui.components.TcScreenTopBar
import dev.trainchat.ui.components.TcStatusPill
import dev.trainchat.ui.qr.QrCode
import dev.trainchat.ui.util.SecureScreen
import dev.trainchat.ui.util.copySensitiveClipboard

@Composable
fun CreateRoomScreen(onBack: () -> Unit) {
    // Экран показывает QR с PSK: без скриншотов и превью в списке задач.
    SecureScreen()
    val context = LocalContext.current
    val connection = AppGraph.connection
    val status by connection.status.collectAsState()
    val payload by connection.pairing.collectAsState()
    val error by connection.error.collectAsState()
    val failure by connection.failure.collectAsState()
    val addresses by connection.localAddresses.collectAsState()
    var notice by remember { mutableStateOf<String?>(null) }
    var confirmClose by remember { mutableStateOf(false) }
    var pendingHotspot by remember { mutableStateOf(false) }
    var showCode by remember { mutableStateOf(false) }

    val wifiPermission = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions(),
    ) { grants ->
        if (grants.isNotEmpty() && grants.values.all { it } && pendingHotspot) {
            notice = null
            connection.startHosting(createHotspot = true)
        } else {
            notice = "Нет доступа к Nearby Wi-Fi. Комната будет работать в общей сети."
            connection.startHosting(createHotspot = false)
        }
        pendingHotspot = false
    }

    fun startHotspot() {
        if (WifiPermissions.allGranted(context)) {
            connection.startHosting(createHotspot = true)
        } else {
            pendingHotspot = true
            wifiPermission.launch(WifiPermissions.required())
        }
    }

    Column(modifier = Modifier.fillMaxSize()) {
        TcScreenTopBar(title = "Новая комната", onBack = onBack)
        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            contentPadding = androidx.compose.foundation.layout.PaddingValues(16.dp, 8.dp, 16.dp, 32.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            item {
                Text(
                    text = "Создайте комнату и покажите QR-код второму устройству.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }

            if (payload == null && status != ConnectionStatus.Connected) {
                item {
                    Card(
                        shape = RoundedCornerShape(20.dp),
                        colors = CardDefaults.cardColors(
                            containerColor = MaterialTheme.colorScheme.surfaceVariant,
                        ),
                    ) {
                        Column(
                            modifier = Modifier.padding(16.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Text(
                                text = "Как подключить гостя",
                                style = MaterialTheme.typography.titleMedium,
                            )
                            Text(
                                text = "Точка доступа — приложение само создаст локальную Wi-Fi-сеть. " +
                                    "Общая сеть — оба устройства уже подключены к одному роутеру или точке доступа.",
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }
                item {
                    Button(
                        onClick = { startHotspot() },
                        modifier = Modifier.fillMaxWidth().height(48.dp),
                    ) {
                        Text("Создать точку доступа")
                    }
                }
                item {
                    OutlinedButton(
                        onClick = { connection.startHosting(createHotspot = false) },
                        modifier = Modifier.fillMaxWidth().height(48.dp),
                    ) {
                        Text("Использовать общую сеть")
                    }
                }
                notice?.let { message ->
                    item {
                        Text(
                            text = message,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error,
                            textAlign = TextAlign.Center,
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                }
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
                item {
                    Text(
                        text = "Гость просит подключиться. Подтвердите вход в диалоге.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.primary,
                        textAlign = TextAlign.Center,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            }

            // RoomClosed обрабатывает AppNavHost (toast + Home): здесь только Failed.
            if (status == ConnectionStatus.Failed) {
                item {
                    Card(
                        colors = CardDefaults.cardColors(
                            containerColor = MaterialTheme.colorScheme.errorContainer,
                        ),
                        shape = RoundedCornerShape(16.dp),
                    ) {
                        Column(modifier = Modifier.padding(16.dp)) {
                            Text(
                                text = "Не удалось создать комнату",
                                style = MaterialTheme.typography.titleMedium,
                            )
                            Text(
                                text = failure?.message
                                    ?: error
                                    ?: "Попробуйте общую сеть или проверьте разрешения.",
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onErrorContainer,
                            )
                            if (failure?.kind in setOf(
                                    ConnectionFailureKind.PERMISSION,
                                    ConnectionFailureKind.LOCATION_OFF,
                                    ConnectionFailureKind.WIFI_OFF,
                                )
                            ) {
                                OutlinedButton(
                                    onClick = {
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
                                    },
                                    modifier = Modifier.fillMaxWidth(),
                                ) {
                                    Text("Открыть настройки")
                                }
                            }
                        }
                    }
                }
            }

            payload?.let { data ->
                item {
                    Card(
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(24.dp),
                        colors = CardDefaults.cardColors(
                            containerColor = MaterialTheme.colorScheme.surfaceVariant,
                        ),
                    ) {
                        Column(
                            modifier = Modifier.padding(16.dp),
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Text(
                                text = "Покажите этот код гостю",
                                style = MaterialTheme.typography.titleMedium,
                            )
                            QrCode(content = data.encode(), modifier = Modifier.size(240.dp))
                            Text(
                                text = "Ключ: ${data.fingerprint()}",
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            data.wifiSsid?.let {
                                Text(
                                    text = "Wi-Fi: $it",
                                    style = MaterialTheme.typography.labelMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                            // Адрес имеет смысл только в общей сети. В режиме
                            // точки доступа гость идёт через её шлюз, а wlan0 —
                            // это интерфейс роутера, он только путает.
                            if (addresses.isNotEmpty() && data.hostAddress != null) {
                                Text(
                                    text = addresses.joinToString(", "),
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    textAlign = TextAlign.Center,
                                )
                            }
                            TextButton(
                                onClick = {
                                    // Код содержит PSK: sensitive-клип + автоочистка.
                                    copySensitiveClipboard(context, data.encode())
                                },
                            ) {
                                Text("Скопировать код комнаты")
                            }
                            Text(
                                text = "Код содержит ключ шифрования — отправляйте его только гостю.",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                textAlign = TextAlign.Center,
                            )
                            TextButton(onClick = { showCode = !showCode }) {
                                Text(if (showCode) "Скрыть код" else "Показать код")
                            }
                            if (showCode) {
                                Text(
                                    text = "Если камера недоступна, отправьте гостю этот код " +
                                        "и попросите вставить его на экране «Присоединиться».",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    textAlign = TextAlign.Center,
                                )
                                Text(
                                    text = data.encode(),
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    textAlign = TextAlign.Center,
                                )
                            }
                        }
                    }
                }
            }

            if (status == ConnectionStatus.Connected) {
                item {
                    Card(
                        shape = RoundedCornerShape(20.dp),
                        colors = CardDefaults.cardColors(
                            containerColor = MaterialTheme.colorScheme.primaryContainer,
                        ),
                    ) {
                        Column(
                            modifier = Modifier.padding(16.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            Text(
                                text = "Гость подключён",
                                style = MaterialTheme.typography.titleMedium,
                            )
                            Text(
                                text = "Можно переходить к совместному просмотру.",
                                style = MaterialTheme.typography.bodyMedium,
                            )
                            TextButton(onClick = onBack) { Text("Открыть комнату") }
                        }
                    }
                }
            }

            if (payload != null || status == ConnectionStatus.Hosting || status == ConnectionStatus.Connected) {
                item {
                    FilledTonalButton(
                        onClick = { confirmClose = true },
                        modifier = Modifier.fillMaxWidth().height(48.dp),
                    ) {
                        Text("Закрыть комнату")
                    }
                }
            }
        }
    }

    if (confirmClose) {
        AlertDialog(
            onDismissRequest = { confirmClose = false },
            title = { Text("Закрыть комнату?") },
            text = { Text("Гость потеряет соединение.") },
            confirmButton = {
                TextButton(onClick = {
                    confirmClose = false
                    connection.closeRoom()
                    onBack()
                }) { Text("Закрыть") }
            },
            dismissButton = {
                TextButton(onClick = { confirmClose = false }) { Text("Отмена") }
            },
        )
    }
}
