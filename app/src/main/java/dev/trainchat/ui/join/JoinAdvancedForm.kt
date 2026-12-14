package dev.trainchat.ui.join

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import dev.trainchat.R
import dev.trainchat.crypto.PairingPayload

@Suppress("FunctionNaming")
@Composable
internal fun ManualAddressForm(
    manualIp: String,
    manualAddressAllowed: Boolean,
    hasPayload: Boolean,
    fieldModifier: Modifier,
    onChange: (String) -> Unit,
    onJoin: () -> Unit,
) {
    // Та же схема валидации, что у кнопок ниже: поле красным,
    // кнопка заблокирована, пока адрес не стал валидным.
    val manualIpInvalid =
        manualIp.isNotBlank() && !PairingPayload.isValidManualHost(manualIp)
    OutlinedTextField(
        value = manualIp,
        onValueChange = onChange,
        modifier = fieldModifier.fillMaxWidth(),
        label = { Text(stringResource(R.string.join_host_address_label)) },
        enabled = manualAddressAllowed,
        isError = manualIpInvalid,
        singleLine = true,
        shape = RoundedCornerShape(16.dp),
    )
    if (manualIpInvalid) {
        Text(
            text = stringResource(R.string.join_invalid_address),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.error,
            textAlign = TextAlign.Center,
            modifier = Modifier.fillMaxWidth(),
        )
    }
    OutlinedButton(
        onClick = onJoin,
        enabled = manualIp.isNotBlank() &&
            !manualIpInvalid &&
            hasPayload &&
            manualAddressAllowed,
        modifier = Modifier.fillMaxWidth().height(48.dp),
    ) {
        Text(stringResource(R.string.join_by_address))
    }
    Text(
        text = if (manualAddressAllowed) {
            stringResource(R.string.join_address_hint_shared)
        } else {
            stringResource(R.string.join_address_hint_hotspot)
        },
        style = MaterialTheme.typography.labelSmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}

@Suppress("FunctionNaming")
@Composable
internal fun RoomCodeForm(roomCode: String, fieldModifier: Modifier, onChange: (String) -> Unit, onJoin: () -> Unit) {
    Text(
        text = stringResource(R.string.join_no_camera_hint),
        style = MaterialTheme.typography.labelSmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
    OutlinedTextField(
        value = roomCode,
        onValueChange = onChange,
        modifier = fieldModifier.fillMaxWidth(),
        label = { Text(stringResource(R.string.join_room_code_label)) },
        singleLine = true,
        shape = RoundedCornerShape(16.dp),
    )
    OutlinedButton(
        onClick = onJoin,
        enabled = roomCode.isNotBlank(),
        modifier = Modifier.fillMaxWidth().height(48.dp),
    ) {
        Text(stringResource(R.string.join_by_code))
    }
}
