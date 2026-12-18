package dev.trainchat.app;

import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;

import androidx.annotation.OptIn;
import androidx.media3.common.Player;
import androidx.media3.common.util.UnstableApi;
import androidx.media3.session.DefaultMediaNotificationProvider;
import androidx.media3.session.MediaSession;
import androidx.media3.session.MediaSessionService;

import java.util.Locale;

/**
 * Медиа-сессия и уведомление плеера (MEDIA-04): управление play/pause/stop
 * со шторки и экрана блокировки. Аналог старого Kotlin
 * `service/PlaybackService.kt` (`MediaSessionService` +
 * `DefaultMediaNotification.Provider`, канал `playback`, id уведомления 3001).
 *
 * <p>Плеером владеет {@link PlayerBridge}: сервис лишь (пере)привязывает
 * {@link MediaSession} к актуальному ExoPlayer при каждой загрузке фильма.
 * Команды контроллера приложения не исполняются напрямую над плеером:
 * {@link PlayerBridge#interceptingPlayer} превращает их в события для Rust,
 * где `AppController` исполняет их тем же путём синхронизации, что кнопки UI.
 */
public final class PlaybackService extends MediaSessionService {
    public static final String CHANNEL_ID = "playback";
    public static final int NOTIFICATION_ID = 3001;

    private static volatile PlaybackService instance;

    private volatile MediaSession session;

    /**
     * Запуск сервиса обычным `startService` (как в старом Kotlin): foreground
     * поднимает сам `MediaSessionService`, когда воспроизведение идёт, —
     * ручной `startForeground` здесь только воевал бы с его менеджером
     * уведомлений. Безопасно вызывать повторно из foreground-контекстов.
     */
    public static void start(Context context) {
        try {
            context.startService(new Intent(context, PlaybackService.class));
        } catch (Exception ignored) {
            // Фоновые ограничения Android: медиа-уведомление попробует
            // показаться при следующем запуске из foreground.
        }
    }

    public static void stop(Context context) {
        try {
            context.stopService(new Intent(context, PlaybackService.class));
        } catch (Exception ignored) {
        }
    }

    /**
     * Перепривязывает сессию к актуальному плееру PlayerBridge. Вызывается
     * после каждой загрузки фильма: ExoPlayer создаётся заново.
     */
    public static void rebind(Context context) {
        PlaybackService current = instance;
        if (current == null) {
            start(context);
            return;
        }
        current.rebindSession();
    }

    @Override
    public void onCreate() {
        super.onCreate();
        instance = this;
        createChannel();

        configureNotificationProvider();

        session = buildSession(PlayerBridge.sessionPlayer());
        if (session != null) {
            addSession(session);
        }
        // Foreground/уведомление — зона ответственности MediaSessionService
        // и провайдера: сервис стартанёт через обычный startService.
    }

    /**
     * R03: единственное место с нестабильным API Media3
     * ({@code DefaultMediaNotificationProvider}). Opt-in ограничен этим
     * методом, а не всем сервисом. Имя канала задаём сами в createChannel()
     * (Builder принимает только @StringRes, своей строки в ресурсах пока нет).
     * Media3 закреплён на версии 1.11.1 в android/app/build.gradle.kts;
     * при обновлении проверьте контракт Builder (tools/test_media3_optin.py).
     */
    @OptIn(markerClass = UnstableApi.class)
    private void configureNotificationProvider() {
        setMediaNotificationProvider(
                new DefaultMediaNotificationProvider.Builder(this)
                        .setChannelId(CHANNEL_ID)
                        .setNotificationId(NOTIFICATION_ID)
                        .build());
    }

    @Override
    public MediaSession onGetSession(MediaSession.ControllerInfo controllerInfo) {
        return session;
    }

    @Override
    public void onDestroy() {
        instance = null;
        if (session != null) {
            removeSession(session);
            session.release();
            session = null;
        }
        super.onDestroy();
    }

    private synchronized void rebindSession() {
        if (session != null) {
            removeSession(session);
            session.release();
            session = null;
        }
        session = buildSession(PlayerBridge.sessionPlayer());
        if (session != null) {
            addSession(session);
        }
    }

    private MediaSession buildSession(Player player) {
        if (player == null) return null;
        Intent intent = new Intent(this, TrainChatActivity.class);
        intent.setFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        PendingIntent activity = PendingIntent.getActivity(
                this, 2, intent,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        return new MediaSession.Builder(this, PlayerBridge.interceptingPlayer(player))
                .setSessionActivity(activity)
                .build();
    }

    private void createChannel() {
        NotificationManager manager =
                (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
        if (manager == null) return;
        NotificationChannel channel = new NotificationChannel(
                CHANNEL_ID, channelName(), NotificationManager.IMPORTANCE_LOW);
        manager.createNotificationChannel(channel);
    }

    private static String channelName() {
        String language = Locale.getDefault().getLanguage();
        return "en".equals(language) ? "Playback" : "Воспроизведение";
    }
}
