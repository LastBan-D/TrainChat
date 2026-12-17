package dev.trainchat.app;

import android.app.Notification;
import android.app.Service;
import android.content.Intent;
import android.os.IBinder;

/**
 * Foreground service на время активной комнаты: держит процесс и сетевой
 * движок живыми, когда приложение свёрнуто. Вся логика — в Rust.
 */
public class TrainChatService extends Service {
    public static final String ACTION_START = "dev.trainchat.app.SERVICE_START";
    public static final String EXTRA_TITLE = "title";
    public static final String EXTRA_TEXT = "text";

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        String title = "TrainChat";
        String text = "Комната открыта";
        if (intent != null) {
            String extraTitle = intent.getStringExtra(EXTRA_TITLE);
            String extraText = intent.getStringExtra(EXTRA_TEXT);
            if (extraTitle != null) title = extraTitle;
            if (extraText != null) text = extraText;
        }
        Notification notification = NativeBridge.buildServiceNotification(this, title, text);
        startForeground(NativeBridge.NOTIFICATION_SERVICE_ID, notification);
        return START_NOT_STICKY;
    }

    @Override
    public void onDestroy() {
        stopForeground(STOP_FOREGROUND_REMOVE);
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }
}
