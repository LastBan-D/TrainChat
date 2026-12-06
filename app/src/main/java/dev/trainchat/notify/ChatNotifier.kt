package dev.trainchat.notify

import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import androidx.core.app.NotificationCompat
import androidx.core.app.Person
import androidx.core.app.RemoteInput
import dev.trainchat.MainActivity
import dev.trainchat.R
import dev.trainchat.chat.ChatMessage

/**
 * Уведомление о новых сообщениях.
 *
 * Текст виден на экране блокировки (`VISIBILITY_PUBLIC`) — так решил владелец.
 * Есть быстрый ответ: `RemoteInput` → [ReplyReceiver], приложение открывать
 * не нужно.
 */
object ChatNotifier {

    private const val NOTIFICATION_ID = 1001

    const val KEY_REPLY = "dev.trainchat.REPLY_TEXT"
    const val ACTION_REPLY = "dev.trainchat.action.REPLY"

    fun show(context: Context, messages: List<ChatMessage>, peerName: String) {
        val manager = context.getSystemService(NotificationManager::class.java) ?: return

        val me = Person.Builder().setName("Я").build()
        val peer = Person.Builder().setName(peerName).build()

        val style = NotificationCompat.MessagingStyle(me)
            .setConversationTitle(peerName)

        messages.takeLast(5).forEach { message ->
            style.addMessage(
                message.text,
                message.sentAtMillis,
                if (message.isMine) me else peer,
            )
        }

        val replyIntent = PendingIntent.getBroadcast(
            context,
            0,
            Intent(context, ReplyReceiver::class.java).setAction(ACTION_REPLY),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE,
        )

        val remoteInput = RemoteInput.Builder(KEY_REPLY)
            .setLabel("Ответить")
            .build()

        val replyAction = NotificationCompat.Action.Builder(
            R.drawable.ic_launcher_foreground,
            "Ответить",
            replyIntent,
        )
            .addRemoteInput(remoteInput)
            .setSemanticAction(NotificationCompat.Action.SEMANTIC_ACTION_REPLY)
            .setShowsUserInterface(false)
            .build()

        val openIntent = PendingIntent.getActivity(
            context,
            1,
            Intent(context, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        val notification = NotificationCompat.Builder(context, NotificationChannels.MESSAGES)
            .setSmallIcon(R.drawable.ic_launcher_foreground)
            .setStyle(style)
            .setContentIntent(openIntent)
            .setAutoCancel(true)
            .setCategory(NotificationCompat.CATEGORY_MESSAGE)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .addAction(replyAction)
            .build()

        manager.notify(NOTIFICATION_ID, notification)
    }

    fun cancel(context: Context) {
        context.getSystemService(NotificationManager::class.java)
            ?.cancel(NOTIFICATION_ID)
    }
}
