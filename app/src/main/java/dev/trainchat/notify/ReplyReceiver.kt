package dev.trainchat.notify

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import androidx.core.app.RemoteInput

/** Принимает текст, введённый в уведомлении, и отправляет его в чат. */
class ReplyReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        val text = notificationReplyText(intent) ?: return

        // Держим процесс живым, пока сообщение реально не ушло: иначе система
        // может убить его сразу после возврата из onReceive, и ответ потеряется.
        val pending = goAsync()
        dispatchNotificationReply(
            context = context,
            text = text,
            send = NotificationActionGateway::sendReply,
            finish = pending::finish,
        )
    }
}

internal fun notificationReplyText(intent: Intent): String? {
    val results = RemoteInput.getResultsFromIntent(intent) ?: return null
    return results.getCharSequence(ChatNotifier.KEY_REPLY)?.toString()?.trim()?.takeIf(String::isNotEmpty)
}

/** Android-independent reply completion seam for delivery and retry behavior. */
internal fun dispatchNotificationReply(
    context: Context,
    text: String,
    send: (String, (Boolean) -> Unit) -> Unit,
    finish: () -> Unit,
) {
    try {
        send(text) { delivered ->
            // При ошибке уведомление оставляем: пользователь должен видеть,
            // что ответ не доставлен, и повторить.
            if (delivered) ChatNotifier.cancel(context)
            finish()
        }
    } catch (_: Throwable) {
        finish()
    }
}
