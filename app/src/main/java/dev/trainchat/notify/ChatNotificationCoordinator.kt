package dev.trainchat.notify

import android.content.Context
import dev.trainchat.chat.ChatNotificationState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

/**
 * Решает, когда показывать уведомление:
 * - только для входящих сообщений;
 * - только если приложение не на переднем плане;
 * - не повторяет уже показанное.
 */
class ChatNotificationCoordinator(
    private val context: Context,
    private val repository: ChatNotificationState,
    private val scope: CoroutineScope,
    private val peerName: () -> String? = { null },
    private val processToken: String,
) {

    @Volatile
    private var appVisible = true

    private var lastNotifiedId: String? = null

    fun start() {
        NotificationChannels.create(context)

        scope.launch {
            repository.messages.collect { messages ->
                val latestIncoming = messages.lastOrNull { !it.isMine && !it.isSystem }
                    ?: return@collect
                if (!appVisible && latestIncoming.id != lastNotifiedId) {
                    lastNotifiedId = latestIncoming.id
                    ChatNotifier.show(
                        context,
                        messages,
                        peerName = resolvePeerName(context, peerName()),
                        roomId = repository.currentRoomId,
                        processToken = processToken,
                    )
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
        if (visible) ChatNotifier.cancel(context)
    }
}

internal fun resolvePeerName(context: Context, name: String?): String = name?.takeIf(String::isNotBlank)
    ?: context.getString(dev.trainchat.R.string.common_peer)
