package dev.trainchat.ui.screens

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import dev.trainchat.BuildConfig
import dev.trainchat.data.RoomHistoryRepository
import dev.trainchat.data.SettingsStore
import dev.trainchat.di.AppGraph
import dev.trainchat.ui.components.TcSectionHeader
import dev.trainchat.ui.components.TcScreenTopBar

@Suppress("DEPRECATION")
@Composable
fun SettingsScreen(
    onDiagnostics: () -> Unit,
) {
    var audioOffset by remember { mutableStateOf(SettingsStore.audioOffsetMs) }
    var showText by remember { mutableStateOf(SettingsStore.showTextInNotifications) }
    var keepAwake by remember { mutableStateOf(SettingsStore.keepScreenOnInPlayer) }
    var powerSaving by remember { mutableStateOf(SettingsStore.powerSaving) }
    var confirmClear by remember { mutableStateOf(false) }

    Column(modifier = Modifier.fillMaxSize()) {
        TcScreenTopBar(title = "Настройки")
        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            contentPadding = androidx.compose.foundation.layout.PaddingValues(16.dp, 4.dp, 16.dp, 32.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            item { TcSectionHeader("Звук") }
            item {
                Card(shape = RoundedCornerShape(18.dp)) {
                    Column(modifier = Modifier.padding(16.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text("Сдвиг звука", modifier = Modifier.weight(1f))
                            Text(
                                text = "$audioOffset мс",
                                style = MaterialTheme.typography.labelLarge,
                                color = MaterialTheme.colorScheme.primary,
                            )
                        }
                        Slider(
                            value = audioOffset.toFloat(),
                            onValueChange = { audioOffset = it.toLong() },
                            onValueChangeFinished = {
                                SettingsStore.audioOffsetMs = audioOffset
                            },
                            valueRange = -500f..500f,
                        )
                        Text(
                            text = "Подберите на слух, чтобы звук в наушниках совпадал у обоих.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }

            item { TcSectionHeader("Уведомления") }
            item {
                Card(shape = RoundedCornerShape(18.dp)) {
                    SettingRow(
                        title = "Текст в уведомлениях",
                        subtitle = "Показывать сообщение на экране блокировки",
                        checked = showText,
                        onCheckedChange = {
                            showText = it
                            SettingsStore.showTextInNotifications = it
                        },
                    )
                }
            }

            item { TcSectionHeader("Просмотр и энергия") }
            item {
                Card(shape = RoundedCornerShape(18.dp)) {
                    Column {
                        SettingRow(
                            title = "Не гасить экран в плеере",
                            subtitle = "Пока идёт воспроизведение",
                            checked = keepAwake,
                            onCheckedChange = {
                                keepAwake = it
                                SettingsStore.keepScreenOnInPlayer = it
                            },
                        )
                        SettingRow(
                            title = "Экономия батареи",
                            subtitle = "Реже якоря и пинги во время просмотра",
                            checked = powerSaving,
                            onCheckedChange = {
                                powerSaving = it
                                SettingsStore.powerSaving = it
                            },
                        )
                    }
                }
            }

            item { TcSectionHeader("Безопасность и данные") }
            item {
                Card(shape = RoundedCornerShape(18.dp)) {
                    Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(
                            text = "Переписка шифруется AES-256-GCM. Ключ выводится из QR-кода " +
                                "и эфемерных ключей ECDH.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        OutlinedButton(
                            onClick = { confirmClear = true },
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Text("Очистить историю сообщений")
                        }
                        OutlinedButton(
                            onClick = { RoomHistoryRepository.clear() },
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Text("Очистить историю комнат")
                        }
                        OutlinedButton(
                            onClick = { AppGraph.connection.closeRoom() },
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Text("Отключиться от собеседника")
                        }
                    }
                }
            }

            item { TcSectionHeader("Диагностика") }
            item {
                Card(shape = RoundedCornerShape(18.dp)) {
                    Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(
                            text = "Журнал подключения, адреса и смещение часов.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Button(
                            onClick = onDiagnostics,
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Text("Открыть диагностику")
                        }
                    }
                }
            }

            item {
                Spacer(Modifier.height(8.dp))
                Text(
                    text = "TrainChat ${BuildConfig.VERSION_NAME} · локальная сеть без интернета",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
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
                }) { Text("Очистить") }
            },
            dismissButton = {
                TextButton(onClick = { confirmClear = false }) { Text("Отмена") }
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
            .padding(horizontal = 16.dp, vertical = 10.dp),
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
