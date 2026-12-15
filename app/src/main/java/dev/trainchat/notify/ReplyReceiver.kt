package dev.trainchat.notify

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import androidx.core.app.RemoteInput

/** Принимает текст, введённый в уведомлении, и отправляет его в чат. */
class ReplyReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        val results = RemoteInput.getResultsFromIntent(intent) ?: return
        val text = results.getCharSequence(ChatNotifier.KEY_REPLY)?.toString()?.trim().orEmpty()
        if (text.isEmpty()) return

        // Держим процесс живым, пока сообщение реально не ушло: иначе система
        // может убить его сразу после возврата из onReceive, и ответ потеряется.
        val pending = goAsync()
        try {
            NotificationActionGateway.sendReply(text) { delivered ->
                // При ошибке уведомление оставляем: пользователь должен видеть,
                // что ответ не доставлен, и повторить.
                if (delivered) ChatNotifier.cancel(context)
                pending.finish()
            }
        } catch (_: Throwable) {
            pending.finish()
        }
    }
}
