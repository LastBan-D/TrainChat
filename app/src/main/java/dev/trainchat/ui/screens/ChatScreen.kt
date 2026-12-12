package dev.trainchat.ui.screens

import android.graphics.BitmapFactory
import android.util.Base64
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.interaction.collectIsDraggedAsState
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.withFrameNanos
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import dev.trainchat.R
import dev.trainchat.chat.ChatMessage
import dev.trainchat.chat.ChatRepository
import dev.trainchat.chat.MessageStatus
import dev.trainchat.connect.ConnectionStatus
import dev.trainchat.di.AppGraph
import dev.trainchat.media.ImageCompressor
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@OptIn(ExperimentalMaterial3Api::class, ExperimentalFoundationApi::class)
@Suppress("DEPRECATION")
@Composable
fun ChatScreen(
    onBack: () -> Unit,
    repository: ChatRepository = AppGraph.chat,
) {
    val messages by repository.messages.collectAsState()
    val peerTyping by repository.peerTyping.collectAsState()
    val peer by AppGraph.connection.peer.collectAsState()
    val participants by AppGraph.connection.participants.collectAsState()
    val connectionState by AppGraph.connection.status.collectAsState()

    var draft by remember { mutableStateOf("") }
    var replyTo by remember { mutableStateOf<ChatMessage?>(null) }
    var editing by remember { mutableStateOf<ChatMessage?>(null) }
    var menuOpen by remember { mutableStateOf(false) }

    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    val clipboard = LocalClipboardManager.current
    val listState = rememberLazyListState()
    val timeFormat = remember { SimpleDateFormat("HH:mm", Locale.getDefault()) }
    val byId = remember(messages) { messages.associateBy { it.id } }

    // Автопрокрутка «как в мессенджере»: следуем за новыми сообщениями, пока
    // пользователь сам не отлистал вверх. Своя отправка всегда возвращает вниз.
    var followBottom by remember { mutableStateOf(true) }
    val isDragged by listState.interactionSource.collectIsDraggedAsState()

    // Меняем followBottom только после реального жеста пользователя:
    // первоначальная компоновка тоже даёт isDragged=false, и если обновлять
    // флаг сразу, он ложно сбрасывается до того, как список доедет до конца.
    var dragInProgress by remember { mutableStateOf(false) }
    LaunchedEffect(isDragged) {
        if (isDragged) {
            dragInProgress = true
        } else if (dragInProgress) {
            followBottom = ChatAutoscrollPolicy.followBottomAfterDrag(listState.canScrollForward)
            dragInProgress = false
        }
    }

    // Первый непустой список (восстановленная история или «Вернуться в
    // комнату») всегда открываем на последнем сообщении. История приходит
    // асинхронно, поэтому ждём именно первого непустого состояния, а не
    // первого кадра экрана.
    var initialScrollDone by remember { mutableStateOf(false) }
    val lastMessageId = messages.lastOrNull()?.id
    LaunchedEffect(messages.size, lastMessageId) {
        if (messages.isEmpty()) return@LaunchedEffect
        if (!initialScrollDone) {
            initialScrollDone = true
            followBottom = true
            // LazyColumn измеряется не сразу: прокручиваем после кадра и
            // повторяем, если список не доехал до конца (большая история).
            repeat(3) {
                withFrameNanos { }
                runCatching { listState.scrollToItem(messages.lastIndex) }
                if (!listState.canScrollForward) return@LaunchedEffect
            }
            return@LaunchedEffect
        }
        if (!ChatAutoscrollPolicy.shouldScroll(messages.size, followBottom)) {
            return@LaunchedEffect
        }
        // Даём кадр на layout нового элемента: без этого прокрутка успевает
        // дойти только до прежнего «дна», и сообщение остаётся ниже.
        withFrameNanos { }
        runCatching { listState.animateScrollToItem(messages.lastIndex) }
    }

    val photoPicker = rememberLauncherForActivityResult(
        ActivityResultContracts.PickVisualMedia(),
    ) { uri ->
        if (uri != null) {
            scope.launch {
                val encoded = withContext(Dispatchers.IO) {
                    ImageCompressor.toBase64Jpeg(context, uri)
                }
                if (encoded != null) {
                    val caption = draft
                    val replyId = replyTo?.id
                    draft = ""
                    replyTo = null
                    followBottom = true
                    repository.sendImage(encoded, caption = caption, replyTo = replyId)
                }
            }
        }
    }

    LaunchedEffect(messages.size) {
        if (messages.any { !it.isMine }) {
            repository.markRead()
        }
    }

    LaunchedEffect(draft) {
        if (draft.isNotBlank() && editing == null) {
            repository.notifyTyping()
        }
    }

    Scaffold(
        modifier = Modifier.imePadding(),
        topBar = {
            TopAppBar(
                title = {
                    Column {
                        Text(
                            if (participants.size > 2) {
                                stringResource(R.string.chat_room_title, participants.size)
                            } else {
                                peer?.name ?: stringResource(R.string.common_chat)
                            },
                        )
                        val subtitle = when {
                            connectionState != ConnectionStatus.Connected -> stringResource(R.string.chat_subtitle_not_connected)
                            peerTyping -> stringResource(R.string.chat_subtitle_typing)
                            participants.size > 2 -> stringResource(R.string.chat_subtitle_participants, participants.size)
                            else -> null
                        }
                        if (subtitle != null) {
                            Text(
                                text = subtitle,
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                },
                navigationIcon = { TextButton(onClick = onBack) { Text(stringResource(R.string.common_back)) } },
                actions = {
                    Box {
                        IconButton(onClick = { menuOpen = true }) { Text("⋮") }
                        DropdownMenu(
                            expanded = menuOpen,
                            onDismissRequest = { menuOpen = false },
                        ) {
                            DropdownMenuItem(
                                text = { Text(stringResource(R.string.common_disconnect_peer)) },
                                onClick = {
                                    menuOpen = false
                                    AppGraph.connection.closeRoom()
                                },
                            )
                        }
                    }
                },
            )
        },
        bottomBar = {
            Column(modifier = Modifier.navigationBarsPadding()) {
                replyTo?.let { message ->
                    ComposerBanner(
                        label = "Ответ",
                        message = message,
                        onClose = { replyTo = null },
                    )
                }
                editing?.let { message ->
                    ComposerBanner(
                        label = stringResource(R.string.chat_editing_label),
                        message = message,
                        onClose = {
                            editing = null
                            draft = ""
                        },
                    )
                }

                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 12.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    IconButton(
                        onClick = {
                            photoPicker.launch(
                                PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly),
                            )
                        },
                    ) {
                        Text("📎")
                    }
                    OutlinedTextField(
                        value = draft,
                        onValueChange = { draft = it.take(ChatRepository.MAX_TEXT_CHARS) },
                        modifier = Modifier.weight(1f),
                        placeholder = { Text("Сообщение") },
                        maxLines = 4,
                        supportingText = if (draft.length > ChatRepository.MAX_TEXT_CHARS - 500) {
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
                    Spacer(Modifier.width(8.dp))
                    Button(
                        onClick = {
                            val text = draft
                            val replyId = replyTo?.id
                            val editingMessage = editing
                            draft = ""
                            replyTo = null
                            editing = null
                            followBottom = true

                            scope.launch {
                                if (editingMessage != null) {
                                    repository.edit(editingMessage.id, text)
                                } else {
                                    repository.send(text, replyTo = replyId)
                                }
                            }
                        },
                        enabled = draft.isNotBlank(),
                    ) {
                        Text(if (editing != null) "✓" else "→")
                    }
                }
            }
        },
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding),
        ) {
            if (connectionState != ConnectionStatus.Connected) {
                Surface(
                    color = MaterialTheme.colorScheme.secondaryContainer,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(
                        text = if (connectionState == ConnectionStatus.Reconnecting) {
                            stringResource(R.string.chat_reconnecting)
                        } else {
                            stringResource(R.string.chat_no_connection)
                        },
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSecondaryContainer,
                    )
                }
            }
            if (messages.isEmpty()) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f),
                    contentAlignment = Alignment.Center,
                ) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        Text(
                            text = "Пока нет сообщений",
                            style = MaterialTheme.typography.titleMedium,
                        )
                        Text(
                            text = stringResource(R.string.chat_empty_hint),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            textAlign = TextAlign.Center,
                        )
                        if (connectionState == ConnectionStatus.Connected) {
                            TextButton(
                                onClick = { scope.launch { repository.send("Привет!") } },
                                modifier = Modifier.padding(top = 4.dp),
                            ) {
                                Text(stringResource(R.string.chat_send_greeting))
                            }
                        }
                    }
                }
            } else {
                LazyColumn(
                    state = listState,
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f)
                        .padding(horizontal = 16.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                    contentPadding = PaddingValues(vertical = 12.dp),
                ) {
                    itemsIndexed(messages, key = { _, message -> message.id }) { index, message ->
                        val previous = messages.getOrNull(index - 1)
                        if (previous == null || !sameDay(previous.sentAtMillis, message.sentAtMillis)) {
                            Text(
                                text = chatDateLabel(message.sentAtMillis),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(vertical = 6.dp),
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                textAlign = TextAlign.Center,
                            )
                        }
                        if (message.isSystem) {
                            Text(
                                text = message.text,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(vertical = 4.dp),
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                textAlign = TextAlign.Center,
                            )
                        } else {
                            MessageBubble(
                                message = message,
                                replied = message.replyTo?.let { byId[it] },
                                timeFormat = timeFormat,
                                onReply = { replyTo = message },
                                onCopy = {
                                    clipboard.setText(AnnotatedString(message.text))
                                },
                                onEdit = if (message.isMine && message.imageBase64 == null) {
                                    {
                                        editing = message
                                        draft = message.text
                                    }
                                } else {
                                    null
                                },
                                onRetry = if (message.isMine && message.status == MessageStatus.Failed) {
                                    { scope.launch { repository.retry(message.id) } }
                                } else {
                                    null
                                },
                                onReact = { emoji -> scope.launch { repository.react(message.id, emoji) } },
                                onDelete = {
                                    scope.launch { repository.delete(message.id) }
                                },
                            )
                        }
                    }
                }
            }
        }
    }
}

private val chatDayFormat = SimpleDateFormat("yyyyMMdd", Locale.US)

private fun sameDay(first: Long, second: Long): Boolean =
    chatDayFormat.format(Date(first)) == chatDayFormat.format(Date(second))

@Composable
private fun chatDateLabel(millis: Long): String {
    val today = chatDayFormat.format(Date())
    val day = chatDayFormat.format(Date(millis))
    return when (day) {
        today -> stringResource(R.string.chat_date_today)
        chatDayFormat.format(Date(System.currentTimeMillis() - 86_400_000L)) ->
            stringResource(R.string.chat_date_yesterday)
        // Локаль берём из конфигурации: Locale.getDefault() в composable
        // не наблюдается Compose и даёт устаревший язык до перезапуска
        // (lint: NonObservableLocale).
        else -> SimpleDateFormat("d MMMM yyyy", LocalConfiguration.current.locales[0])
            .format(Date(millis))
    }
}

@Composable
private fun ComposerBanner(
    label: String,
    message: ChatMessage,
    onClose: () -> Unit,
) {
    val photoLabel = stringResource(R.string.common_photo)
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = label,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.primary,
            )
            Text(
                text = message.text.ifBlank { if (message.imageBase64 != null) photoLabel else "Сообщение" },
                style = MaterialTheme.typography.bodySmall,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        TextButton(onClick = onClose) { Text("✕") }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun MessageBubble(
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
    val photoLabel = stringResource(R.string.common_photo)

    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = if (message.isMine) Arrangement.End else Arrangement.Start,
    ) {
        Box {
            Card(
                modifier = Modifier
                    .widthIn(max = 300.dp)
                    .combinedClickable(
                        onClick = { },
                        onLongClick = { menuVisible = true },
                    ),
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
                                        if (quoted.imageBase64 != null) photoLabel else "Сообщение"
                                    },
                                    style = MaterialTheme.typography.bodySmall,
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        }
                    }

                    message.imageBase64?.let { encoded ->
                        val bitmap by produceState(
                            initialValue = photoCache.get(message.id),
                            message.id,
                            encoded,
                        ) {
                            if (value == null) {
                                value = withContext(Dispatchers.IO) {
                                    runCatching {
                                        val bytes = Base64.decode(encoded, Base64.DEFAULT)
                                        val options = BitmapFactory.Options().apply {
                                            inSampleSize = 2
                                        }
                                        BitmapFactory.decodeByteArray(
                                            bytes,
                                            0,
                                            bytes.size,
                                            options,
                                        )
                                    }.getOrNull()?.also { photoCache.put(message.id, it) }
                                }
                            }
                        }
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
                    text = { Text("Ответить") },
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
                    text = { Text("Удалить") },
                    onClick = {
                        menuVisible = false
                        onDelete()
                    },
                )
            }
        }
    }
}

@Composable
private fun statusLabel(message: ChatMessage): String = when {
    !message.isMine -> ""
    message.status == MessageStatus.Sending -> "…"
    message.status == MessageStatus.Failed -> stringResource(R.string.chat_status_not_sent)
    message.status == MessageStatus.Sent -> "✓"
    message.status == MessageStatus.Delivered -> "✓✓"
    else -> stringResource(R.string.chat_status_read)
}

/** Кэш декодированных фото в байтах, а не в количестве: иначе 16 крупных фото — это OOM. */
private val photoCache = object : android.util.LruCache<String, android.graphics.Bitmap>(
    4 * 1024 * 1024,
) {
    override fun sizeOf(key: String, value: android.graphics.Bitmap): Int = value.byteCount
}
