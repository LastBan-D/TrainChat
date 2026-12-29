package dev.trainchat.notify

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import androidx.core.app.RemoteInput
import java.util.concurrent.atomic.AtomicBoolean

/** Принимает текст, введённый в уведомлении, и отправляет его в чат. */
class ReplyReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        val target = notificationReplyTarget(intent) ?: return
        val text = notificationReplyText(intent) ?: return

        // Держим процесс живым, пока сообщение реально не ушло: иначе система
        // может убить его сразу после возврата из onReceive, и ответ потеряется.
        val pending = goAsync()
        val finished = AtomicBoolean(false)
        val handler = Handler(Looper.getMainLooper())
        val timeout = Runnable {
            if (finished.compareAndSet(false, true)) pending?.finish()
        }
        // goAsync() имеет ограниченное окно (~10 с). Долгая отправка не должна
        // превращаться в «ошибку» и дубль при повторе: отправка продолжает
        // жить в scope приложения и сама обновит/снимет своё уведомление.
        handler.postDelayed(timeout, RECEIVER_TIMEOUT_MS)
        dispatchNotificationReply(
            context = context,
            roomId = target.roomId,
            processToken = target.processToken,
            sessionInstanceId = target.sessionInstanceId,
            text = text,
            notificationInstance = ChatNotifier.Instance(target.sessionInstanceId, target.latestMessageId),
            send = { sourceRoom, token, sessionId, reply, result ->
                NotificationActionGateway.sendReply(sourceRoom, token, sessionId, reply, result)
            },
            finish = {
                handler.removeCallbacks(timeout)
                timeout.run()
            },
        )
    }

    private companion object {
        const val RECEIVER_TIMEOUT_MS = 9_000L
    }
}

internal data class NotificationReplyTarget(
    val roomId: String,
    val processToken: String,
    val sessionInstanceId: String,
    val latestMessageId: String? = null,
)

internal fun notificationReplyTarget(intent: Intent): NotificationReplyTarget? {
    val roomId = intent.getStringExtra(ChatNotifier.EXTRA_ROOM_ID)?.takeIf(String::isNotBlank) ?: return null
    val processToken = intent.getStringExtra(ChatNotifier.EXTRA_PROCESS_TOKEN)?.takeIf(String::isNotBlank) ?: return null
    val sessionId = intent.getStringExtra(ChatNotifier.EXTRA_SESSION_ID)?.takeIf(String::isNotBlank) ?: return null
    return NotificationReplyTarget(roomId, processToken, sessionId, intent.getStringExtra(ChatNotifier.EXTRA_MESSAGE_ID))
}

internal fun notificationReplyText(intent: Intent): String? {
    val results = RemoteInput.getResultsFromIntent(intent) ?: return null
    return results.getCharSequence(ChatNotifier.KEY_REPLY)?.toString()?.trim()?.takeIf(String::isNotEmpty)
}

/** Android-independent reply completion seam for delivery and retry behavior. */
internal fun dispatchNotificationReply(
    context: Context,
    roomId: String,
    processToken: String,
    sessionInstanceId: String?,
    text: String,
    send: (String, String, String?, String, (Boolean) -> Unit) -> Unit,
    notificationInstance: ChatNotifier.Instance? = ChatNotifier.currentInstance(),
    finish: () -> Unit,
) {
    try {
        send(roomId, processToken, sessionInstanceId, text) { delivered ->
            // При ошибке уведомление оставляем: пользователь должен видеть,
            // что ответ не доставлен, и повторить.
            if (delivered) {
                if (notificationInstance != null) {
                    ChatNotifier.cancelIfCurrent(context, notificationInstance)
                } else if (ChatNotifier.currentInstance() == null) {
                    ChatNotifier.cancel(context)
                }
            }
            finish()
        }
    } catch (_: Throwable) {
        finish()
    }
}
