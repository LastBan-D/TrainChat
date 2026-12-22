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
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import dev.trainchat.R
import dev.trainchat.data.SettingsStore
import dev.trainchat.di.AppGraph
import dev.trainchat.diag.DiagnosticsLog
import dev.trainchat.net.LocalAddresses
import dev.trainchat.ui.components.connectionPresentation
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun DiagnosticsScreen(onBack: () -> Unit) {
    val context = LocalContext.current
    val status by AppGraph.connection.status.collectAsState()
    val error by AppGraph.connection.error.collectAsState()
    val messages by AppGraph.chat.messages.collectAsState()
    val unread by AppGraph.chat.unread.collectAsState()
    val log by DiagnosticsLog.entries.collectAsState()
    var localInterfaceCount by remember { mutableStateOf(0) }

    var offsetMs by remember { mutableStateOf<Long?>(null) }
    var samples by remember { mutableStateOf(0) }
    val clockOffset = offsetMs?.let { stringResource(R.string.format_milliseconds, it) }
        ?: stringResource(R.string.diag_no_samples)

    LaunchedEffect(Unit) {
        while (true) {
            offsetMs = AppGraph.sync.offsetMs()
            samples = AppGraph.sync.sampleCount()
            delay(1_000)
        }
    }

    // Перечисление NetworkInterface — блокирующий IO. Раньше оно звалось на
    // Main раз в секунду вместе с обновлением метрик; вынесли в IO и
    // уменьшили частоту до 5 с: адреса меняются редко, а экран перестал
    // подтормаживать.
    LaunchedEffect(Unit) {
        while (true) {
            localInterfaceCount = withContext(Dispatchers.IO) { LocalAddresses.entries().size }
            delay(5_000)
        }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.common_diagnostics)) },
                navigationIcon = { TextButton(onClick = onBack) { Text(stringResource(R.string.common_back)) } },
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
                    stringResource(R.string.diag_row_connection) to connectionPresentation(status).title,
                    stringResource(R.string.diag_row_peer) to if (status == dev.trainchat.connect.ConnectionStatus.Connected) {
                        stringResource(R.string.diag_peer_connected)
                    } else {
                        "—"
                    },
                    stringResource(R.string.diag_row_role) to if (AppGraph.connection.isHost) stringResource(R.string.diag_role_host) else stringResource(R.string.diag_role_guest),
                    stringResource(R.string.diag_row_addresses) to stringResource(R.string.diag_network_count, localInterfaceCount),
                    stringResource(R.string.diag_row_error) to (error ?: "—"),
                ),
            )

            InfoCard(
                rows = listOf(
                    stringResource(R.string.diag_row_clock_offset) to clockOffset,
                    stringResource(R.string.diag_row_samples) to samples.toString(),
                    stringResource(R.string.diag_row_messages) to messages.size.toString(),
                    stringResource(R.string.diag_row_unread) to unread.toString(),
                    stringResource(R.string.diag_row_audio_offset) to stringResource(
                        R.string.format_milliseconds,
                        SettingsStore.audioOffsetMs,
                    ),
                ),
            )

            Text(
                text = stringResource(R.string.diag_no_connection_hint),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )

            Spacer(Modifier.height(8.dp))
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(16.dp)) {
                    Text(text = stringResource(R.string.diag_log_title), style = MaterialTheme.typography.titleSmall)
                    Spacer(Modifier.height(8.dp))
                    if (log.isEmpty()) {
                        Text(
                            text = stringResource(R.string.diag_log_empty),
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
                Text(stringResource(R.string.diag_share_log))
            }
            Spacer(Modifier.height(16.dp))
        }
    }
}

private fun shareLog(context: android.content.Context) {
    val intent = android.content.Intent(android.content.Intent.ACTION_SEND).apply {
        type = "text/plain"
        putExtra(android.content.Intent.EXTRA_SUBJECT, context.getString(R.string.diag_share_subject))
        putExtra(android.content.Intent.EXTRA_TEXT, DiagnosticsLog.asText())
    }
    context.startActivity(
        android.content.Intent.createChooser(intent, context.getString(R.string.diag_share_chooser)),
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
