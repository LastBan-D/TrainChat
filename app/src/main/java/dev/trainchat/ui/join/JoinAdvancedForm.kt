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
@Suppress("FunctionNaming")
@Composable
internal fun RoomCodeForm(roomCode: String, modifier: Modifier, onChange: (String) -> Unit, onJoin: () -> Unit) {
    Text(
        text = stringResource(R.string.join_no_camera_hint),
        style = MaterialTheme.typography.labelSmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
    OutlinedTextField(
        value = roomCode,
        onValueChange = onChange,
        modifier = modifier.fillMaxWidth(),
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
