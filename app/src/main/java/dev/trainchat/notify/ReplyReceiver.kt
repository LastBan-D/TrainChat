package dev.trainchat.notify

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import androidx.core.app.RemoteInput

/** Принимает текст, введённый в уведомлении, и отправляет его в чат. */
class ReplyReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        val target = notificationReplyTarget(intent) ?: return
        val text = notificationReplyText(intent) ?: return
        val roomId = target.roomId
        val processToken = target.processToken

        // Держим процесс живым, пока сообщение реально не ушло: иначе система
        // может убить его сразу после возврата из onReceive, и ответ потеряется.
        val pending = goAsync()
        dispatchNotificationReply(
            context = context,
            roomId = roomId,
            processToken = processToken,
            text = text,
            send = { sourceRoom, token, reply, result -> NotificationActionGateway.sendReply(sourceRoom, token, reply, result) },
            finish = { pending?.finish() },
        )
    }
}

internal data class NotificationReplyTarget(val roomId: String, val processToken: String)

internal fun notificationReplyTarget(intent: Intent): NotificationReplyTarget? {
    val roomId = intent.getStringExtra(ChatNotifier.EXTRA_ROOM_ID)?.takeIf(String::isNotBlank) ?: return null
    val processToken = intent.getStringExtra(ChatNotifier.EXTRA_PROCESS_TOKEN)?.takeIf(String::isNotBlank) ?: return null
    return NotificationReplyTarget(roomId, processToken)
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
    text: String,
    send: (String, String, String, (Boolean) -> Unit) -> Unit,
    finish: () -> Unit,
) {
    try {
        send(roomId, processToken, text) { delivered ->
            // При ошибке уведомление оставляем: пользователь должен видеть,
            // что ответ не доставлен, и повторить.
            if (delivered) ChatNotifier.cancel(context)
            finish()
        }
    } catch (_: Throwable) {
        finish()
    }
}
