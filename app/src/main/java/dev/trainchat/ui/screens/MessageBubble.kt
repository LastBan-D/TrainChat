package dev.trainchat.ui.screens

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.Base64
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import dev.trainchat.R
import dev.trainchat.chat.ChatMessage
import dev.trainchat.chat.MessageStatus
import java.text.SimpleDateFormat
import java.util.Date
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun MessageBubble(
    message: ChatMessage,
    replied: ChatMessage?,
    timeFormat: SimpleDateFormat,
    onReply: () -> Unit,
    onCopy: () -> Unit,
    onEdit: (() -> Unit)?,
    onRetry: (() -> Unit)?,
    onReact: (String) -> Unit,
    onDelete: () -> Unit,
) {
    var menuVisible by remember { mutableStateOf(false) }
    var showPhoto by remember { mutableStateOf(false) }
    var confirmDelete by remember { mutableStateOf(false) }
    val photoLabel = stringResource(R.string.common_photo)
    val messageActionsLabel = stringResource(R.string.common_message_actions)
    val replyLabel = stringResource(R.string.common_reply)
    val deleteLabel = stringResource(R.string.common_delete)
    val messageState = messageStateDescription(message)

    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = if (message.isMine) Arrangement.End else Arrangement.Start,
    ) {
        Box {
            Card(
                modifier = Modifier
                    .widthIn(max = 300.dp)
                    .combinedClickable(
                        onClick = { menuVisible = true },
                        onLongClickLabel = messageActionsLabel,
                        onLongClick = { menuVisible = true },
                    )
                    .semantics {
                        if (messageState.isNotEmpty()) stateDescription = messageState
                        customActions = listOf(
                            CustomAccessibilityAction(messageActionsLabel) {
                                menuVisible = true
                                true
                            },
                        )
                    },
                colors = CardDefaults.cardColors(
                    containerColor = if (message.isMine) {
                        MaterialTheme.colorScheme.primaryContainer
                    } else {
                        MaterialTheme.colorScheme.surfaceVariant
                    },
                ),
            ) {
                Column(modifier = Modifier.padding(8.dp)) {
                    if (!message.isMine) {
                        message.senderName?.takeIf { it.isNotBlank() }?.let { sender ->
                            Text(
                                text = sender,
                                modifier = Modifier.padding(horizontal = 8.dp),
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.primary,
                            )
                        }
                    }
                    replied?.let { quoted ->
                        Card(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(bottom = 6.dp),
                            colors = CardDefaults.cardColors(
                                containerColor = MaterialTheme.colorScheme.surface.copy(alpha = 0.4f),
                            ),
                        ) {
                            Column(modifier = Modifier.padding(6.dp)) {
                                Text(
                                    text = if (quoted.isMine) stringResource(R.string.chat_reply_you) else stringResource(R.string.common_peer),
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.primary,
                                )
                                Text(
                                    text = quoted.text.ifBlank {
                                        if (quoted.imageBase64 != null) photoLabel else stringResource(R.string.common_message)
                                    },
                                    style = MaterialTheme.typography.bodySmall,
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        }
                    }

                    message.imageBase64?.let { encoded ->
                        val photo = rememberDecodedPhoto(message.id, encoded)
                        val bitmap = photo.bitmap
                        if (bitmap != null) {
                            Image(
                                bitmap = bitmap.asImageBitmap(),
                                contentDescription = photoLabel,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .heightIn(max = 240.dp)
                                    .clickable { showPhoto = true },
                                contentScale = ContentScale.Crop,
                            )
                        } else {
                            Text(photoPlaceholder(photo.failed))
                        }
                        if (showPhoto && bitmap != null) {
                            Dialog(
                                onDismissRequest = { showPhoto = false },
                                properties = DialogProperties(usePlatformDefaultWidth = false),
                            ) {
                                Box(
                                    modifier = Modifier
                                        .fillMaxSize()
                                        .background(Color.Black)
                                        .clickable { showPhoto = false },
                                    contentAlignment = Alignment.Center,
                                ) {
                                    Image(
                                        bitmap = bitmap.asImageBitmap(),
                                        contentDescription = photoLabel,
                                        modifier = Modifier.fillMaxWidth(),
                                        contentScale = ContentScale.Fit,
                                    )
                                }
                            }
                        }
                    }

                    if (message.text.isNotBlank()) {
                        Text(
                            text = message.text,
                            style = MaterialTheme.typography.bodyLarge,
                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp),
                        )
                    }

                    if (message.reactions.isNotEmpty()) {
                        Row(
                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp),
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            message.reactions.forEach { (emoji, count) ->
                                Text(
                                    text = "$emoji $count",
                                    style = MaterialTheme.typography.labelSmall,
                                    modifier = Modifier
                                        .clip(RoundedCornerShape(10.dp))
                                        .background(MaterialTheme.colorScheme.surface.copy(alpha = 0.45f))
                                        .padding(horizontal = 6.dp, vertical = 2.dp),
                                )
                            }
                        }
                    }

                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(top = 2.dp, start = 8.dp, end = 8.dp),
                        horizontalArrangement = Arrangement.End,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = timeFormat.format(Date(message.sentAtMillis)),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        val label = statusLabel(message)
                        if (label.isNotEmpty()) {
                            Spacer(Modifier.width(4.dp))
                            Text(
                                text = label,
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }
            }

            DropdownMenu(
                expanded = menuVisible,
                onDismissRequest = { menuVisible = false },
            ) {
                DropdownMenuItem(
                    text = { Text(replyLabel) },
                    onClick = {
                        menuVisible = false
                        onReply()
                    },
                )
                if (message.text.isNotBlank()) {
                    DropdownMenuItem(
                        text = { Text(stringResource(R.string.common_copy)) },
                        onClick = {
                            menuVisible = false
                            onCopy()
                        },
                    )
                }
                if (onEdit != null) {
                    DropdownMenuItem(
                        text = { Text(stringResource(R.string.common_edit)) },
                        onClick = {
                            menuVisible = false
                            onEdit()
                        },
                    )
                }
                if (onRetry != null) {
                    DropdownMenuItem(
                        text = { Text(stringResource(R.string.common_retry)) },
                        onClick = {
                            menuVisible = false
                            onRetry()
                        },
                    )
                }
                listOf("👍", "❤️", "😂").forEach { emoji ->
                    DropdownMenuItem(
                        text = { Text(emoji) },
                        onClick = {
                            menuVisible = false
                            onReact(emoji)
                        },
                    )
                }
                DropdownMenuItem(
                    text = { Text(deleteLabel) },
                    onClick = {
                        menuVisible = false
                        confirmDelete = true
                    },
                )
            }
        }
    }

    if (confirmDelete) {
        AlertDialog(
            onDismissRequest = { confirmDelete = false },
            title = { Text(stringResource(R.string.common_confirm_delete_message_title)) },
            text = {
                Text(
                    stringResource(
                        if (message.isMine) R.string.common_confirm_delete_message_body else R.string.chat_delete_local_body,
                    ),
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    confirmDelete = false
                    onDelete()
                }) { Text(deleteLabel) }
            },
            dismissButton = {
                TextButton(onClick = { confirmDelete = false }) {
                    Text(stringResource(R.string.common_cancel))
                }
            },
        )
    }
}

private fun decodeChatPhoto(encoded: String): Bitmap? {
    val bytes = Base64.decode(encoded, Base64.DEFAULT)
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
    if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
    val longSide = maxOf(bounds.outWidth, bounds.outHeight)
    var sampleSize = 1
    while (longSide > sampleSize * 1_280L) {
        sampleSize *= 2
    }
    val options = BitmapFactory.Options().apply { inSampleSize = sampleSize }
    return BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)
}

@Composable
private fun messageStateDescription(message: ChatMessage): String = if (!message.isMine) {
    ""
} else {
    when (message.status) {
        MessageStatus.Sending -> stringResource(R.string.chat_state_sending)
        MessageStatus.Failed -> stringResource(R.string.chat_state_failed)
        MessageStatus.Sent -> stringResource(R.string.chat_state_sent)
        MessageStatus.Delivered -> stringResource(R.string.chat_state_delivered)
        MessageStatus.Read -> stringResource(R.string.chat_state_read)
    }
}

@Composable
private fun statusLabel(message: ChatMessage): String = when {
    !message.isMine && message.imagePending && message.status == MessageStatus.Failed -> stringResource(R.string.chat_photo_load_failed)
    !message.isMine -> ""
    message.status == MessageStatus.Sending -> "…"
    message.status == MessageStatus.Failed -> stringResource(R.string.chat_status_not_sent)
    message.status == MessageStatus.Sent -> "✓"
    message.status == MessageStatus.Delivered -> "✓✓"
    else -> stringResource(R.string.chat_status_read)
}

private data class PhotoCacheKey(val messageId: String, val encoded: String)

private data class DecodedPhoto(val bitmap: Bitmap?, val failed: Boolean = false)

@Composable
private fun photoPlaceholder(failed: Boolean): String = stringResource(
    if (failed) R.string.chat_photo_load_failed else R.string.chat_photo_loading,
)

@Composable
private fun rememberDecodedPhoto(messageId: String, encoded: String): DecodedPhoto {
    val photoKey = PhotoCacheKey(messageId, encoded)
    return key(photoKey) {
        produceState(DecodedPhoto(photoCache.get(photoKey))) {
            if (value.bitmap != null) return@produceState
            val bitmap = withContext(Dispatchers.IO) {
                runCatching { decodeChatPhoto(encoded) }.getOrNull()?.also { photoCache.put(photoKey, it) }
            }
            value = DecodedPhoto(bitmap, failed = bitmap == null)
        }.value
    }
}

private val photoCache = object : android.util.LruCache<PhotoCacheKey, Bitmap>(
    4 * 1024 * 1024,
) {
    override fun sizeOf(key: PhotoCacheKey, value: Bitmap): Int = value.byteCount + key.encoded.length * Char.SIZE_BYTES
}
