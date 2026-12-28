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
        onValueChange = { onDraftChange(limitChatText(it)) },
        modifier = modifier,
        placeholder = { Text(placeholder) },
        singleLine = compact,
        maxLines = if (compact) 1 else 4,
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

internal fun limitChatText(text: String): String {
    val limit = ChatRepository.MAX_TEXT_CHARS
    if (text.length <= limit) return text
    return text.take(if (text[limit - 1].isHighSurrogate()) limit - 1 else limit)
}
