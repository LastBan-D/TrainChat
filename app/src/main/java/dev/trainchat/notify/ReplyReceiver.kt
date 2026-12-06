package dev.trainchat.notify

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import androidx.core.app.RemoteInput
import dev.trainchat.di.AppGraph

/** Принимает текст, введённый в уведомлении, и отправляет его в чат. */
class ReplyReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        val results = RemoteInput.getResultsFromIntent(intent) ?: return
        val text = results.getCharSequence(ChatNotifier.KEY_REPLY)?.toString()?.trim().orEmpty()
        if (text.isEmpty()) return

        // После смерти процесса AppGraph ещё не создан — поднимаем.
        if (!AppGraph.isInitialized) {
            AppGraph.init(context.applicationContext)
        }

        AppGraph.sendFromNotification(text)
        ChatNotifier.cancel(context)
    }
}
