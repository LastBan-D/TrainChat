package dev.trainchat.notify

import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.core.app.NotificationCompat
import androidx.core.app.Person
import androidx.core.app.RemoteInput
import dev.trainchat.MainActivity
import dev.trainchat.R
import dev.trainchat.chat.ChatMessage
import dev.trainchat.data.SettingsStore

/**
 * Уведомление о новых сообщениях.
 *
 * На экране блокировки уведомление всегда `VISIBILITY_PRIVATE`: текст
 * сообщения не должен быть виден без разблокировки.
 * Есть быстрый ответ: `RemoteInput` → [ReplyReceiver], приложение открывать
 * не нужно.
 */
object ChatNotifier {

    private const val NOTIFICATION_ID = 1001

    const val KEY_REPLY = "dev.trainchat.REPLY_TEXT"
    const val ACTION_REPLY = "dev.trainchat.action.REPLY"
    const val EXTRA_ROOM_ID = "dev.trainchat.ROOM_ID"
    const val EXTRA_PROCESS_TOKEN = "dev.trainchat.PROCESS_TOKEN"

    fun show(context: Context, messages: List<ChatMessage>, peerName: String, roomId: String?, processToken: String) {
        val manager = context.getSystemService(NotificationManager::class.java) ?: return

        val me = Person.Builder().setName(context.getString(R.string.notification_me)).build()
        val peer = Person.Builder().setName(peerName).build()

        val style = NotificationCompat.MessagingStyle(me)
            .setConversationTitle(peerName)

        messages.filterNot { it.isSystem }.takeLast(5).forEach { message ->
            val body = message.text.ifBlank {
                if (message.imageBase64 != null) {
                    context.getString(R.string.notification_photo_preview)
                } else {
                    context.getString(R.string.common_message)
                }
            }
            style.addMessage(
                body,
                message.sentAtMillis,
                if (message.isMine) me else peer,
            )
        }

        val replyAction = roomId?.let { sourceRoom ->
            val replyIntent = PendingIntent.getBroadcast(
                context,
                0,
                Intent(context, ReplyReceiver::class.java)
                    .setAction(ACTION_REPLY)
                    .setData(
                        Uri.Builder()
                            .scheme("trainchat")
                            .authority("notification-reply")
                            .appendPath(sourceRoom)
                            .appendPath(processToken)
                            .build(),
                    )
                    .putExtra(EXTRA_ROOM_ID, sourceRoom)
                    .putExtra(EXTRA_PROCESS_TOKEN, processToken),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE,
            )
            val replyLabel = context.getString(R.string.common_reply)
            val remoteInput = RemoteInput.Builder(KEY_REPLY).setLabel(replyLabel).build()
            NotificationCompat.Action.Builder(R.drawable.ic_launcher_foreground, replyLabel, replyIntent)
                .addRemoteInput(remoteInput)
                .setSemanticAction(NotificationCompat.Action.SEMANTIC_ACTION_REPLY)
                .setShowsUserInterface(false)
                .build()
        }

        val openIntent = PendingIntent.getActivity(
            context,
            1,
            Intent(context, MainActivity::class.java)
                .putExtra(MainActivity.EXTRA_OPEN_CHAT, true),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        val builder = NotificationCompat.Builder(context, NotificationChannels.MESSAGES)
            .setSmallIcon(R.drawable.ic_launcher_foreground)
            .setContentIntent(openIntent)
            .setAutoCancel(true)
            .setCategory(NotificationCompat.CATEGORY_MESSAGE)
            .setPriority(NotificationCompat.PRIORITY_HIGH)

        if (SettingsStore.showTextInNotifications) {
            builder
                .setStyle(style)
                .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
                .apply { replyAction?.let(::addAction) }
        } else {
            builder
                .setContentTitle(peerName)
                .setContentText(context.getString(R.string.notification_new_message))
                .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
                .apply { replyAction?.let(::addAction) }
        }

        manager.notify(NOTIFICATION_ID, builder.build())
    }

    fun cancel(context: Context) {
        context.getSystemService(NotificationManager::class.java)
            ?.cancel(NOTIFICATION_ID)
    }
}
