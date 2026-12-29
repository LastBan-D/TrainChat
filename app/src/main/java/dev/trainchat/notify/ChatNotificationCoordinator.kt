package dev.trainchat.notify

import android.content.Context
import dev.trainchat.chat.ChatMessage
import dev.trainchat.chat.ChatNotificationState
import dev.trainchat.model.hasIncompleteImage
import dev.trainchat.model.isUnreadIncoming
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

/**
 * Решает, когда показывать уведомление:
 * - только для входящих сообщений;
 * - показывается при переходе в фон, даже если сообщение пришло на переднем
 *   плане вне чата;
 * - не повторяет уже показанное;
 * - отменяется при прочтении (unread == 0) или завершении сессии, а не на
 *   любой onResume, пока сообщение остаётся непрочитанным.
 */
class ChatNotificationCoordinator(
    context: Context,
    private val repository: ChatNotificationState,
    private val scope: CoroutineScope,
    private val peerName: () -> String? = { null },
    private val processToken: String,
    private val sessionInstanceId: () -> String? = { null },
) {
    private val context = context.applicationContext

    @Volatile
    private var appVisible = true

    @Volatile
    private var latestMessages: List<ChatMessage> = emptyList()

    private var lastNotifiedId: String? = null

    fun start() {
        NotificationChannels.create(context)

        scope.launch {
            repository.notificationMessages.collect { messages ->
                val shown = lastNotifiedId
                if (shown != null &&
                    latestMessages.takeLast(5).any { old ->
                        messages.none { it.id == old.id && it.text == old.text }
                    }
                ) {
                    ChatNotifier.cancelIfCurrent(context, ChatNotifier.Instance(sessionInstanceId(), shown))
                }
                latestMessages = messages
                val latest = latestIncoming()
                if (latest == null && messages.none { it.id == lastNotifiedId && it.isUnreadIncoming }) {
                    ChatNotifier.cancelIfCurrent(context, ChatNotifier.Instance(sessionInstanceId(), lastNotifiedId))
                } else if (latest != null && !appVisible && latest.id != lastNotifiedId) {
                    notify(messages, latest)
                }
            }
        }

        scope.launch {
            repository.unread.collect { unread ->
                if (unread == 0) ChatNotifier.cancel(context)
            }
        }
    }

    fun setAppVisible(visible: Boolean) {
        appVisible = visible
        if (!visible) {
            // Messages received while the app was foreground on Home/Player/
            // Settings produced no notification; show the latest unread now.
            val messages = latestMessages
            val latest = latestIncoming()
            if (latest != null && latest.id != lastNotifiedId) {
                notify(messages, latest)
            }
        }
    }

    /** Session ended/closed/replaced: stale notifications and quick replies must not survive. */
    fun onSessionEnded() {
        lastNotifiedId = null
        latestMessages = emptyList()
        ChatNotifier.cancel(context)
    }

    private fun latestIncoming(): ChatMessage? = latestMessages.lastOrNull {
        it.id == repository.latestReceivedId && it.isUnreadIncoming && !it.hasIncompleteImage
    }

    private fun notify(messages: List<ChatMessage>, latest: ChatMessage) {
        val shown = ChatNotifier.show(
            context,
            messages,
            peerName = resolvePeerName(context, peerName()),
            roomId = repository.currentRoomId,
            processToken = replyToken(processToken, latest.senderId, latest.senderKey),
            sessionInstanceId = sessionInstanceId(),
        )
        if (shown) lastNotifiedId = latest.id
    }
}

internal fun resolvePeerName(context: Context, name: String?): String = name?.takeIf(String::isNotBlank)
    ?: context.getString(dev.trainchat.R.string.common_peer)

internal fun replyToken(process: String, sender: String?, key: String?): String {
    if (sender.isNullOrBlank() || key.isNullOrBlank()) return process
    return "$process|$sender|$key"
}
