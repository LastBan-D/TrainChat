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
import androidx.compose.ui.unit.dp
import dev.trainchat.di.AppGraph
import kotlinx.coroutines.delay

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun DiagnosticsScreen(onBack: () -> Unit) {
    val status by AppGraph.connection.status.collectAsState()
    val peer by AppGraph.connection.peer.collectAsState()
    val addresses by AppGraph.connection.localAddresses.collectAsState()
    val error by AppGraph.connection.error.collectAsState()
    val messages by AppGraph.chat.messages.collectAsState()
    val unread by AppGraph.chat.unread.collectAsState()

    var offsetMs by remember { mutableStateOf<Long?>(null) }
    var samples by remember { mutableStateOf(0) }

    LaunchedEffect(Unit) {
        while (true) {
            offsetMs = AppGraph.sync.offsetMs()
            samples = AppGraph.sync.sampleCount()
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
                    "Адреса" to addresses.joinToString(", ").ifBlank { "—" },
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
            Spacer(Modifier.height(16.dp))
        }
    }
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
