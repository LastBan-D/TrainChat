package dev.trainchat.app;

import android.app.NotificationManager;
import android.app.RemoteInput;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.os.Bundle;

/** Быстрый ответ на сообщение прямо из уведомления. */
public class ReplyReceiver extends BroadcastReceiver {
    @Override
    public void onReceive(Context context, Intent intent) {
        Bundle results = RemoteInput.getResultsFromIntent(intent);
        if (results == null) {
            return;
        }
        CharSequence reply = results.getCharSequence(NativeBridge.REPLY_KEY);
        if (reply == null || reply.length() == 0) {
            return;
        }
        NativeBridge.nativeOnNotificationReply(reply.toString());
        NotificationManager manager = (NotificationManager)
                context.getSystemService(Context.NOTIFICATION_SERVICE);
        if (manager != null) {
            manager.cancel(NativeBridge.NOTIFICATION_CHAT_ID);
        }
    }
}
