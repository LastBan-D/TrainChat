package dev.trainchat.ui.screens

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import dev.trainchat.R
import dev.trainchat.chat.ChatRepository

@Suppress("FunctionNaming")
@Composable
internal fun ChatComposer(
    draft: String,
    onDraftChange: (String) -> Unit,
    modifier: Modifier = Modifier,
    placeholder: String = stringResource(R.string.common_message),
    compact: Boolean = false,
) {
    OutlinedTextField(
        value = draft,
        onValueChange = { onDraftChange(it.take(ChatRepository.MAX_TEXT_CHARS)) },
        modifier = modifier,
        placeholder = { Text(placeholder) },
        maxLines = if (compact) 3 else 4,
        supportingText = if (!compact && draft.length > ChatRepository.MAX_TEXT_CHARS - 500) {
            {
                Text(
                    text = stringResource(R.string.chat_char_counter, draft.length, ChatRepository.MAX_TEXT_CHARS),
                    style = MaterialTheme.typography.labelSmall,
                )
            }
        } else {
            null
        },
    )
}
