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
    const val EXTRA_SESSION_ID = "dev.trainchat.SESSION_ID"

    const val EXTRA_MESSAGE_ID = "dev.trainchat.NOTIFICATION_MESSAGE_ID"

    /** Identity of the currently shown message notification (session + newest incoming). */
    data class Instance(val sessionInstanceId: String?, val latestMessageId: String?)

    @Volatile
    private var shown: Instance? = null

    fun currentInstance(): Instance? = shown

    @Synchronized
    fun show(
        context: Context,
        messages: List<ChatMessage>,
        peerName: String,
        roomId: String?,
        processToken: String,
        sessionInstanceId: String? = null,
    ): Boolean {
        val manager = context.getSystemService(NotificationManager::class.java) ?: return false
        if (!manager.areNotificationsEnabled()) return false
        if (manager.getNotificationChannel(NotificationChannels.MESSAGES)?.importance == NotificationManager.IMPORTANCE_NONE) {
            return false
        }
        val latestIncomingId = messages.lastOrNull { !it.isMine && !it.isSystem }?.id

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
                if (message.isMine) {
                    me
                } else {
                    message.senderName?.takeIf(String::isNotBlank)?.let { Person.Builder().setName(it).build() } ?: peer
                },
            )
        }

        val replyAction = roomId?.takeIf { !sessionInstanceId.isNullOrBlank() }?.let { sourceRoom ->
            val sourceSession = sessionInstanceId.orEmpty()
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
                            .appendPath(sourceSession)
                            .appendPath(latestIncomingId.orEmpty())
                            .build(),
                    )
                    .putExtra(EXTRA_ROOM_ID, sourceRoom)
                    .putExtra(EXTRA_PROCESS_TOKEN, processToken)
                    .putExtra(EXTRA_SESSION_ID, sourceSession)
                    .putExtra(EXTRA_MESSAGE_ID, latestIncomingId),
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

        try {
            manager.notify(NOTIFICATION_ID, builder.build())
        } catch (_: SecurityException) {
            return false
        }
        shown = Instance(sessionInstanceId, latestIncomingId)
        return true
    }

    fun setPreviewEnabled(context: Context, enabled: Boolean) {
        SettingsStore.showTextInNotifications = enabled
        if (!enabled) cancel(context)
    }

    @Synchronized
    fun cancel(context: Context) {
        shown = null
        context.getSystemService(NotificationManager::class.java)
            ?.cancel(NOTIFICATION_ID)
    }

    /** Cancels only when [expected] is still the shown notification (not a newer message). */
    @Synchronized
    fun cancelIfCurrent(context: Context, expected: Instance?) {
        if (expected != null && shown == expected) cancel(context)
    }
}
