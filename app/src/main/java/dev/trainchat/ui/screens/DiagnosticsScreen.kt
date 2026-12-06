package dev.trainchat.ui.screens

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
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
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import dev.trainchat.di.AppGraph
import dev.trainchat.diag.DiagnosticsLog
import dev.trainchat.net.LocalAddresses
import kotlinx.coroutines.delay

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun DiagnosticsScreen(onBack: () -> Unit) {
    val context = LocalContext.current
    val status by AppGraph.connection.status.collectAsState()
    val peer by AppGraph.connection.peer.collectAsState()
    val error by AppGraph.connection.error.collectAsState()
    val messages by AppGraph.chat.messages.collectAsState()
    val unread by AppGraph.chat.unread.collectAsState()
    val log by DiagnosticsLog.entries.collectAsState()
    var localAddresses by remember { mutableStateOf<List<String>>(emptyList()) }

    var offsetMs by remember { mutableStateOf<Long?>(null) }
    var samples by remember { mutableStateOf(0) }

    LaunchedEffect(Unit) {
        while (true) {
            offsetMs = AppGraph.sync.offsetMs()
            samples = AppGraph.sync.sampleCount()
            localAddresses = LocalAddresses.detailed().map { (iface, ip) -> "$iface: $ip" }
            delay(1_000)
        }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("Диагностика") },
                navigationIcon = { TextButton(onClick = onBack) { Text("Назад") } },
            )
        },
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .padding(horizontal = 20.dp)
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Spacer(Modifier.height(4.dp))

            InfoCard(
                rows = listOf(
                    "Соединение" to status.name,
                    "Собеседник" to (peer?.name ?: "—"),
                    "Роль" to if (AppGraph.connection.isHost) "хост" else "гость",
                    "Адреса" to localAddresses.joinToString(", ").ifBlank { "—" },
                    "Ошибка" to (error ?: "—"),
                ),
            )

            InfoCard(
                rows = listOf(
                    "Смещение часов" to (offsetMs?.let { "$it мс" } ?: "нет замеров"),
                    "Замеров" to samples.toString(),
                    "Сообщений" to messages.size.toString(),
                    "Непрочитанных" to unread.toString(),
                    "Сдвиг звука" to "${dev.trainchat.data.SettingsStore.audioOffsetMs} мс",
                ),
            )

            Text(
                text = "Если соединения нет: оба телефона должны быть в одной Wi-Fi-сети. " +
                    "Проверьте, что точка доступа включена и второй телефон к ней подключён.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )

            Spacer(Modifier.height(8.dp))
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(16.dp)) {
                    Text(text = "Журнал", style = MaterialTheme.typography.titleSmall)
                    Spacer(Modifier.height(8.dp))
                    if (log.isEmpty()) {
                        Text(
                            text = "Пока пусто",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    } else {
                        log.takeLast(40).forEach { line ->
                            Text(
                                text = line,
                                style = MaterialTheme.typography.bodySmall.copy(
                                    fontFamily = FontFamily.Monospace,
                                ),
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }
            }

            Button(
                onClick = { shareLog(context) },
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text("Поделиться журналом")
            }
            Spacer(Modifier.height(16.dp))
        }
    }
}

private fun shareLog(context: android.content.Context) {
    val intent = android.content.Intent(android.content.Intent.ACTION_SEND).apply {
        type = "text/plain"
        putExtra(android.content.Intent.EXTRA_SUBJECT, "TrainChat: журнал подключения")
        putExtra(android.content.Intent.EXTRA_TEXT, DiagnosticsLog.asText())
    }
    context.startActivity(
        android.content.Intent.createChooser(intent, "Отправить журнал"),
    )
}

@Composable
private fun InfoCard(rows: List<Pair<String, String>>) {
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            rows.forEach { (label, value) ->
                Row(modifier = Modifier.fillMaxWidth()) {
                    Text(
                        text = label,
                        modifier = Modifier.weight(1f),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Text(
                        text = value,
                        style = MaterialTheme.typography.bodyMedium,
                    )
                }
            }
        }
    }
}
