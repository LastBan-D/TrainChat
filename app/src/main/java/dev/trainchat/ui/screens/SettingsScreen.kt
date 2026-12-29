package dev.trainchat.ui.screens

import android.content.Intent
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderState
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.core.net.toUri
import dev.trainchat.BuildConfig
import dev.trainchat.R
import dev.trainchat.connect.ConnectionStatus
import dev.trainchat.ui.components.TcScreenTopBar
import dev.trainchat.ui.components.TcSectionHeader
import dev.trainchat.ui.state.SettingsStateHolder
import dev.trainchat.update.GithubReleaseChecker
import dev.trainchat.update.VersionCheckResult
import kotlinx.coroutines.launch

@Suppress("DEPRECATION")
@Composable
fun SettingsScreen(
    onDiagnostics: () -> Unit,
    state: SettingsStateHolder,
) {
    var confirmClear by remember { mutableStateOf(false) }
    var confirmRooms by remember { mutableStateOf(false) }
    var confirmDisconnect by remember { mutableStateOf(false) }
    val status by state.connectionStatus.collectAsState()
    val connected = status != ConnectionStatus.Idle &&
        status != ConnectionStatus.RoomClosed &&
        status != ConnectionStatus.Failed
    val playbackSettings = playbackSettings(state)
    val updateSettings = updateSettings()
    val securitySettings = securitySettings()

    Column(modifier = Modifier.fillMaxSize()) {
        TcScreenTopBar(title = stringResource(R.string.common_settings))
        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            contentPadding = androidx.compose.foundation.layout.PaddingValues(16.dp, 4.dp, 16.dp, 32.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            playbackSettings()

            securitySettings()

            item { TcSectionHeader(stringResource(R.string.settings_section_data)) }
            item {
                Card(shape = RoundedCornerShape(18.dp)) {
                    Column(modifier = Modifier.padding(8.dp)) {
                        TextButton(
                            onClick = { confirmClear = true },
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Text(stringResource(R.string.common_clear_messages), color = MaterialTheme.colorScheme.error)
                        }
                        TextButton(
                            onClick = { confirmRooms = true },
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Text(stringResource(R.string.common_clear_rooms), color = MaterialTheme.colorScheme.error)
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
                            Text(stringResource(R.string.common_open_diagnostics))
                        }
                    }
                }
            }

            updateSettings()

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

    SettingsDialogs(state, confirmClear, confirmRooms, confirmDisconnect) {
        confirmClear = false
        confirmRooms = false
        confirmDisconnect = false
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

@Composable
private fun playbackSettings(state: SettingsStateHolder): LazyListScope.() -> Unit {
    val audioOffset = remember {
        SliderState(
            state.audioOffsetMs.toFloat(),
            0,
            -500f..500f,
        )
    }
    var showText by remember { mutableStateOf(state.showTextInNotifications) }
    var keepAwake by remember { mutableStateOf(state.keepScreenOnInPlayer) }
    var powerSaving by remember { mutableStateOf(state.powerSaving) }
    var pauseInBackground by remember { mutableStateOf(state.pauseInBackground) }
    return {
        item { TcSectionHeader(stringResource(R.string.settings_section_sound)) }
        item {
            Card(shape = RoundedCornerShape(18.dp)) {
                Column(modifier = Modifier.padding(16.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(stringResource(R.string.settings_audio_offset_title), modifier = Modifier.weight(1f))
                        Text(
                            text = stringResource(R.string.format_milliseconds, audioOffset.value.toLong()),
                            style = MaterialTheme.typography.labelLarge,
                            color = MaterialTheme.colorScheme.primary,
                        )
                    }
                    Slider(
                        state = audioOffset,
                        onValueChange = { audioOffset.value = it },
                        onValueChangeFinished = {
                            state.setAudioOffset(audioOffset.value.toLong())
                        },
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
                val notificationContext = LocalContext.current
                SettingRow(
                    title = stringResource(R.string.settings_show_text_title),
                    subtitle = stringResource(R.string.settings_show_text_subtitle),
                    checked = showText,
                    onCheckedChange = {
                        showText = it
                        dev.trainchat.notify.ChatNotifier.setPreviewEnabled(notificationContext, it)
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
                            state.setKeepScreenOnInPlayer(it)
                        },
                    )
                    SettingRow(
                        title = stringResource(R.string.settings_power_saving_title),
                        subtitle = stringResource(R.string.settings_power_saving_subtitle),
                        checked = powerSaving,
                        onCheckedChange = {
                            powerSaving = it
                            state.setPowerSaving(it)
                        },
                    )
                    SettingRow(
                        title = stringResource(R.string.settings_pause_background_title),
                        subtitle = stringResource(R.string.settings_pause_background_subtitle),
                        checked = pauseInBackground,
                        onCheckedChange = {
                            pauseInBackground = it
                            state.setPauseInBackground(it)
                        },
                    )
                }
            }
        }
    }
}

@Suppress("DEPRECATION")
@Composable
private fun updateSettings(): LazyListScope.() -> Unit {
    var updateResult by remember { mutableStateOf<VersionCheckResult?>(null) }
    var checkingUpdate by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    return {
        item { TcSectionHeader(stringResource(R.string.settings_section_updates)) }
        item {
            Card(shape = RoundedCornerShape(18.dp)) {
                Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(
                        enabled = !checkingUpdate,
                        onClick = {
                            checkingUpdate = true
                            updateResult = null
                            scope.launch {
                                try {
                                    updateResult = GithubReleaseChecker.check(BuildConfig.VERSION_NAME, BuildConfig.VERSION_CODE)
                                } finally {
                                    checkingUpdate = false
                                }
                            }
                        },
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text(
                            if (checkingUpdate) {
                                stringResource(R.string.settings_checking_update)
                            } else {
                                stringResource(R.string.settings_check_update)
                            },
                        )
                    }
                    when (val result = updateResult) {
                        is VersionCheckResult.UpdateAvailable -> {
                            Text(stringResource(R.string.settings_update_available, result.release.version))
                            TextButton(
                                onClick = {
                                    try {
                                        context.startActivity(Intent(Intent.ACTION_VIEW, result.release.url.toUri()))
                                    } catch (_: android.content.ActivityNotFoundException) {
                                        showBrowserError(context)
                                    } catch (_: SecurityException) {
                                        showBrowserError(context)
                                    }
                                },
                            ) { Text(stringResource(R.string.settings_open_release)) }
                        }
                        is VersionCheckResult.UpToDate -> {
                            Text(stringResource(R.string.settings_update_current, result.release.version))
                        }
                        is VersionCheckResult.Failed -> {
                            val message = when (result.reason) {
                                VersionCheckResult.Reason.NETWORK -> R.string.settings_update_failed
                                VersionCheckResult.Reason.INVALID_RESPONSE -> R.string.settings_update_invalid_response
                                VersionCheckResult.Reason.SERVICE_UNAVAILABLE -> R.string.settings_update_service_unavailable
                            }
                            Text(stringResource(message))
                        }
                        null -> Unit
                    }
                }
            }
        }
    }
}

@Composable
private fun securitySettings(): LazyListScope.() -> Unit {
    var showCrypto by remember { mutableStateOf(false) }
    return {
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
    }
}

@Composable
private fun SettingsDialogs(
    state: SettingsStateHolder,
    confirmClear: Boolean,
    confirmRooms: Boolean,
    confirmDisconnect: Boolean,
    dismiss: () -> Unit,
) {
    if (confirmClear) {
        AlertDialog(
            onDismissRequest = { dismiss() },
            title = { Text(stringResource(R.string.dialog_clear_history_title)) },
            text = { Text(stringResource(R.string.dialog_clear_history_message)) },
            confirmButton = {
                TextButton(onClick = {
                    state.clearMessages()
                    dismiss()
                }) { Text(stringResource(R.string.common_clear)) }
            },
            dismissButton = {
                TextButton(onClick = { dismiss() }) { Text(stringResource(R.string.common_cancel)) }
            },
        )
    }

    if (confirmRooms) {
        ClearRoomsDialog(state::clearRooms, dismiss)
    }

    if (confirmDisconnect) {
        AlertDialog(
            onDismissRequest = { dismiss() },
            title = { Text(stringResource(R.string.dialog_disconnect_title)) },
            text = { Text(stringResource(R.string.dialog_disconnect_message)) },
            confirmButton = {
                TextButton(onClick = {
                    state.disconnect()
                    dismiss()
                }) { Text(stringResource(R.string.common_disconnect)) }
            },
            dismissButton = {
                TextButton(onClick = { dismiss() }) { Text(stringResource(R.string.common_cancel)) }
            },
        )
    }
}

private fun showBrowserError(context: android.content.Context) {
    android.widget.Toast.makeText(context, R.string.settings_no_browser, android.widget.Toast.LENGTH_LONG).show()
}

@Composable
internal fun ClearRoomsDialog(confirm: () -> Unit, dismiss: () -> Unit) {
    AlertDialog(
        onDismissRequest = { dismiss() },
        title = { Text(stringResource(R.string.dialog_clear_rooms_title)) },
        text = { Text(stringResource(R.string.dialog_clear_rooms_message)) },
        confirmButton = {
            TextButton(onClick = {
                confirm()
                dismiss()
            }) { Text(stringResource(R.string.common_clear)) }
        },
        dismissButton = {
            TextButton(onClick = { dismiss() }) { Text(stringResource(R.string.common_cancel)) }
        },
    )
}
