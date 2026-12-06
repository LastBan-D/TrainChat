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
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import dev.trainchat.data.SettingsStore
import dev.trainchat.di.AppGraph

@OptIn(ExperimentalMaterial3Api::class)
@Suppress("DEPRECATION")
@Composable
fun SettingsScreen(
    onBack: () -> Unit,
    onDiagnostics: () -> Unit,
) {
    var audioOffset by remember { mutableStateOf(SettingsStore.audioOffsetMs) }
    var showText by remember { mutableStateOf(SettingsStore.showTextInNotifications) }
    var keepAwake by remember { mutableStateOf(SettingsStore.keepScreenOnInPlayer) }
    var powerSaving by remember { mutableStateOf(SettingsStore.powerSaving) }
    var confirmClear by remember { mutableStateOf(false) }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("Настройки") },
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
            Spacer(Modifier.height(8.dp))

            Text(
                text = "Звук",
                style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.primary,
            )
            Text(
                text = "Сдвиг звука: ${audioOffset} мс",
                style = MaterialTheme.typography.bodyMedium,
            )
            Slider(
                value = audioOffset.toFloat(),
                onValueChange = {
                    audioOffset = it.toLong()
                    SettingsStore.audioOffsetMs = audioOffset
                },
                valueRange = -500f..500f,
            )
            Text(
                text = "Подберите на слух, чтобы звук в наушниках совпадал у обоих.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )

            Spacer(Modifier.height(12.dp))
            Text(
                text = "Уведомления",
                style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.primary,
            )
            SettingRow(
                title = "Показывать текст в уведомлениях",
                subtitle = "Если выключить — на экране блокировки будет только «Новое сообщение»",
                checked = showText,
                onCheckedChange = {
                    showText = it
                    SettingsStore.showTextInNotifications = it
                },
            )
            Text(
                text = "Энергопотребление",
                style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.primary,
            )
            SettingRow(
                title = "Экономия батареи",
                subtitle = "Якори каждые 8 с, пинги каждые 30 с, меньше подстроек скорости",
                checked = powerSaving,
                onCheckedChange = {
                    powerSaving = it
                    SettingsStore.powerSaving = it
                },
            )
            SettingRow(
                title = "Не гасить экран в плеере",
                subtitle = "Пока идёт воспроизведение",
                checked = keepAwake,
                onCheckedChange = {
                    keepAwake = it
                    SettingsStore.keepScreenOnInPlayer = it
                },
            )

            Spacer(Modifier.height(12.dp))
            Text(
                text = "Безопасность",
                style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.primary,
            )
            Text(
                text = "Переписка шифруется AES-256-GCM. Ключ выводится из QR-кода " +
                    "и эфемерных ключей ECDH: посторонний не расшифрует трафик, " +
                    "даже подключившись к той же Wi-Fi-сети.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )

            Spacer(Modifier.height(16.dp))
            Button(onClick = onDiagnostics, modifier = Modifier.fillMaxWidth()) {
                Text("Диагностика соединения")
            }
            Spacer(Modifier.height(8.dp))
            Button(
                onClick = { confirmClear = true },
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text("Очистить историю")
            }
            Spacer(Modifier.height(8.dp))
            Button(
                onClick = { AppGraph.connection.disconnect() },
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text("Отключиться от собеседника")
            }
            Spacer(Modifier.height(24.dp))
        }
    }

    if (confirmClear) {
        AlertDialog(
            onDismissRequest = { confirmClear = false },
            title = { Text("Очистить историю?") },
            text = { Text("Сообщения будут удалены с этого телефона безвозвратно.") },
            confirmButton = {
                TextButton(onClick = {
                    AppGraph.chat.clear()
                    confirmClear = false
                }) {
                    Text("Очистить")
                }
            },
            dismissButton = {
                TextButton(onClick = { confirmClear = false }) {
                    Text("Отмена")
                }
            },
        )
    }
}

@Composable
private fun SettingRow(
    title: String,
    subtitle: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(text = title, style = MaterialTheme.typography.bodyLarge)
            Text(
                text = subtitle,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Switch(checked = checked, onCheckedChange = onCheckedChange)
    }
}
