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
import androidx.compose.foundation.selection.toggleable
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
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import dev.trainchat.BuildConfig
import dev.trainchat.R
import dev.trainchat.connect.ConnectionStatus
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
    var pauseInBackground by remember { mutableStateOf(SettingsStore.pauseInBackground) }
    var confirmClear by remember { mutableStateOf(false) }
    var confirmRooms by remember { mutableStateOf(false) }
    var confirmDisconnect by remember { mutableStateOf(false) }
    var showCrypto by remember { mutableStateOf(false) }
    val status by AppGraph.connection.status.collectAsState()
    val connected = status != ConnectionStatus.Idle &&
        status != ConnectionStatus.RoomClosed &&
        status != ConnectionStatus.Failed

    Column(modifier = Modifier.fillMaxSize()) {
        TcScreenTopBar(title = "Настройки")
        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            contentPadding = androidx.compose.foundation.layout.PaddingValues(16.dp, 4.dp, 16.dp, 32.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            item { TcSectionHeader(stringResource(R.string.settings_section_sound)) }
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
                            text = stringResource(R.string.settings_audio_offset_hint),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }

            item { TcSectionHeader(stringResource(R.string.settings_section_notifications)) }
            item {
                Card(shape = RoundedCornerShape(18.dp)) {
                    SettingRow(
                        title = stringResource(R.string.settings_show_text_title),
                        subtitle = stringResource(R.string.settings_show_text_subtitle),
                        checked = showText,
                        onCheckedChange = {
                            showText = it
                            SettingsStore.showTextInNotifications = it
                        },
                    )
                }
            }

            item { TcSectionHeader(stringResource(R.string.settings_section_playback)) }
            item {
                Card(shape = RoundedCornerShape(18.dp)) {
                    Column {
                        SettingRow(
                            title = stringResource(R.string.settings_keep_awake_title),
                            subtitle = stringResource(R.string.settings_keep_awake_subtitle),
                            checked = keepAwake,
                            onCheckedChange = {
                                keepAwake = it
                                SettingsStore.keepScreenOnInPlayer = it
                            },
                        )
                        SettingRow(
                            title = stringResource(R.string.settings_power_saving_title),
                            subtitle = stringResource(R.string.settings_power_saving_subtitle),
                            checked = powerSaving,
                            onCheckedChange = {
                                powerSaving = it
                                SettingsStore.powerSaving = it
                            },
                        )
                        SettingRow(
                            title = stringResource(R.string.settings_pause_background_title),
                            subtitle = stringResource(R.string.settings_pause_background_subtitle),
                            checked = pauseInBackground,
                            onCheckedChange = {
                                pauseInBackground = it
                                SettingsStore.pauseInBackground = it
                            },
                        )
                    }
                }
            }

            item { TcSectionHeader(stringResource(R.string.settings_section_security)) }
            item {
                Card(shape = RoundedCornerShape(18.dp)) {
                    Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(
                                text = stringResource(R.string.settings_crypto_title),
                                modifier = Modifier.weight(1f),
                                style = MaterialTheme.typography.bodyMedium,
                            )
                            TextButton(onClick = { showCrypto = !showCrypto }) {
                                Text(if (showCrypto) stringResource(R.string.common_hide) else stringResource(R.string.common_details))
                            }
                        }
                        if (showCrypto) {
                            Text(
                                text = stringResource(R.string.settings_crypto_body),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }
            }

            item { TcSectionHeader(stringResource(R.string.settings_section_data)) }
            item {
                Card(shape = RoundedCornerShape(18.dp)) {
                    Column(modifier = Modifier.padding(8.dp)) {
                        TextButton(
                            onClick = { confirmClear = true },
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Text("Очистить историю сообщений", color = MaterialTheme.colorScheme.error)
                        }
                        TextButton(
                            onClick = { confirmRooms = true },
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Text("Очистить историю комнат", color = MaterialTheme.colorScheme.error)
                        }
                        if (connected) {
                            TextButton(
                                onClick = { confirmDisconnect = true },
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                Text(stringResource(R.string.common_disconnect_peer), color = MaterialTheme.colorScheme.error)
                            }
                        }
                    }
                }
            }

            item { TcSectionHeader(stringResource(R.string.common_diagnostics)) }
            item {
                Card(shape = RoundedCornerShape(18.dp)) {
                    Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(
                            text = stringResource(R.string.settings_diagnostics_hint),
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
                    text = stringResource(R.string.settings_footer, BuildConfig.VERSION_NAME),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }

    if (confirmClear) {
        AlertDialog(
            onDismissRequest = { confirmClear = false },
            title = { Text(stringResource(R.string.dialog_clear_history_title)) },
            text = { Text(stringResource(R.string.dialog_clear_history_message)) },
            confirmButton = {
                TextButton(onClick = {
                    AppGraph.chat.clear()
                    confirmClear = false
                }) { Text(stringResource(R.string.common_clear)) }
            },
            dismissButton = {
                TextButton(onClick = { confirmClear = false }) { Text(stringResource(R.string.common_cancel)) }
            },
        )
    }

    if (confirmRooms) {
        AlertDialog(
            onDismissRequest = { confirmRooms = false },
            title = { Text(stringResource(R.string.dialog_clear_rooms_title)) },
            text = { Text(stringResource(R.string.dialog_clear_rooms_message)) },
            confirmButton = {
                TextButton(onClick = {
                    RoomHistoryRepository.clearAsync()
                    confirmRooms = false
                }) { Text(stringResource(R.string.common_clear)) }
            },
            dismissButton = {
                TextButton(onClick = { confirmRooms = false }) { Text(stringResource(R.string.common_cancel)) }
            },
        )
    }

    if (confirmDisconnect) {
        AlertDialog(
            onDismissRequest = { confirmDisconnect = false },
            title = { Text(stringResource(R.string.dialog_disconnect_title)) },
            text = { Text(stringResource(R.string.dialog_disconnect_message)) },
            confirmButton = {
                TextButton(onClick = {
                    AppGraph.connection.closeRoom()
                    confirmDisconnect = false
                }) { Text(stringResource(R.string.common_disconnect)) }
            },
            dismissButton = {
                TextButton(onClick = { confirmDisconnect = false }) { Text(stringResource(R.string.common_cancel)) }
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
            .toggleable(
                value = checked,
                role = Role.Switch,
                onValueChange = onCheckedChange,
            )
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
        Switch(checked = checked, onCheckedChange = null)
    }
}
