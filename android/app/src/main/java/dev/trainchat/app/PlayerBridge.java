package dev.trainchat.app;

import android.app.Activity;
import android.graphics.Color;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.view.GestureDetector;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewParent;
import android.view.Window;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.widget.FrameLayout;

import androidx.annotation.OptIn;
import androidx.media3.common.AudioAttributes;
import androidx.media3.common.C;
import androidx.media3.common.ForwardingPlayer;
import androidx.media3.common.MediaItem;
import androidx.media3.common.MediaMetadata;
import androidx.media3.common.PlaybackParameters;
import androidx.media3.common.Player;
import androidx.media3.common.PlaybackException;
import androidx.media3.common.util.UnstableApi;
import androidx.media3.exoplayer.ExoPlayer;
import androidx.media3.ui.PlayerView;

/**
 * Тонкая обёртка над Media3 ExoPlayer. Все вызовы ExoPlayer выполняются в
 * главном потоке; Rust опрашивает позицию через volatile-кэш.
 */
public final class PlayerBridge {
    private static final Handler MAIN = new Handler(Looper.getMainLooper());

    private static volatile ExoPlayer player;
    private static PlayerView playerView;
    private static int lastLeft = -1;
    private static int lastTop = -1;
    private static int lastWidth = -1;
    private static int lastHeight = -1;

    private static volatile long durationMs = 0;
    private static volatile boolean playing = false;
    private static volatile boolean ended = false;
    private static volatile long basePosition = 0;
    private static volatile long baseTime = 0;
    private static volatile float speed = 1.0f;

    // Коды медиа-команд для Rust (`platform::media_command_from_jni`).
    public static final int CMD_PLAY = 1;
    public static final int CMD_PAUSE = 2;
    public static final int CMD_STOP = 3;
    public static final int CMD_TOGGLE_CONTROLS = 4;
    public static final int CMD_SEEK = 5;
    public static final int CMD_SKIP = 6;

    /** Команда управления из Java (шторка, медиа-кнопки, жесты) → Rust. */
    public static native void nativeMediaCommand(int command, long value);

    static void pushMediaCommand(int command, long value) {
        try {
            nativeMediaCommand(command, value);
        } catch (Throwable ignored) {
            // Старый .so без символа во время разработки: событие просто
            // теряется, воспроизведение при этом не ломается.
        }
    }

    /** Актуальный ExoPlayer для медиа-сессии (PlaybackService). */
    static Player sessionPlayer() {
        return player;
    }

    /**
     * Обёртка плеера для MediaSession: команды play/pause/stop/seek от
     * контроллеров (шторка, экран блокировки, медиа-кнопки) превращаются в
     * события Rust и исполняются там обычным путём синхронизации, а не
     * напрямую над этим плеером.
     */
    static Player interceptingPlayer(Player real) {
        return new InterceptingPlayer(real, PlayerBridge::pushMediaCommand);
    }

    /**
     * R03: нестабильные API Media3 ({@link ForwardingPlayer} и
     * {@code Player.Commands.Builder}, включая переопределения методов
     * {@code Player}) изолированы в этом одном классе. Opt-in локальный:
     * класс {@link PlayerBridge} и остальные адаптеры его не требуют.
     * Версия Media3 закреплена в android/app/build.gradle.kts (media3 1.11.1);
     * при обновлении Media3 контракт этого класса пересматривается отдельно
     * (тест tools/test_media3_optin.py сверяет версию с комментарием).
     */
    @OptIn(markerClass = UnstableApi.class)
    static final class InterceptingPlayer extends ForwardingPlayer {
        /** Куда уходят команды: в production — JNI-события Rust, в тесте — запись. */
        interface CommandSink {
            void send(int command, long value);
        }

        private final CommandSink sink;

        InterceptingPlayer(Player player, CommandSink sink) {
            super(player);
            this.sink = sink;
        }

        // ВАЖНО: ForwardingPlayer.play()/pause() делегируют напрямую в
        // завёрнутый плеер, а MediaSession вызывает именно их. Поэтому
        // перехватываем всю мутирующую поверхность, иначе гость мог бы
        // играть/перематывать локально в обход синхронизации с хостом.
        @Override
        public void setPlayWhenReady(boolean playWhenReady) {
            sink.send(playWhenReady ? CMD_PLAY : CMD_PAUSE, 0);
        }

        @Override
        public void play() {
            sink.send(CMD_PLAY, 0);
        }

        @Override
        public void pause() {
            sink.send(CMD_PAUSE, 0);
        }

        @Override
        public void stop() {
            sink.send(CMD_STOP, 0);
        }

        @Override
        public void seekTo(long positionMs) {
            sink.send(CMD_SEEK, positionMs);
        }

        @Override
        public void seekTo(int mediaItemIndex, long positionMs) {
            sink.send(CMD_SEEK, positionMs);
        }

        @Override
        public void seekBack() {
            sink.send(CMD_SKIP, -getSeekBackIncrement());
        }

        @Override
        public void seekForward() {
            sink.send(CMD_SKIP, getSeekForwardIncrement());
        }

        // Один media item: prev/next/default-position бессмысленны, а
        // ⏮ в уведомлении Медиа-провайдера иначе прыгает в начало.
        @Override
        public void seekToPrevious() {
        }

        @Override
        public void seekToNext() {
        }

        @Override
        public void seekToPreviousMediaItem() {
        }

        @Override
        public void seekToNextMediaItem() {
        }

        @Override
        public void seekToDefaultPosition() {
        }

        @Override
        public void seekToDefaultPosition(int mediaItemIndex) {
        }

        // Смена плейлиста снаружи запрещена: фильм выбирает только UI/Rust.
        @Override
        public void setMediaItem(MediaItem mediaItem) {
        }

        @Override
        public void setMediaItem(MediaItem mediaItem, long startPositionMs) {
        }

        @Override
        public void setMediaItem(MediaItem mediaItem, boolean resetPosition) {
        }

        @Override
        public void setMediaItems(java.util.List<MediaItem> mediaItems) {
        }

        @Override
        public void setMediaItems(java.util.List<MediaItem> mediaItems,
                                  boolean resetPosition) {
        }

        @Override
        public void setMediaItems(java.util.List<MediaItem> mediaItems,
                                  int startIndex, long startPositionMs) {
        }

        @Override
        public void addMediaItem(MediaItem mediaItem) {
        }

        @Override
        public void addMediaItem(int index, MediaItem mediaItem) {
        }

        @Override
        public void addMediaItems(java.util.List<MediaItem> mediaItems) {
        }

        @Override
        public void addMediaItems(int index, java.util.List<MediaItem> mediaItems) {
        }

        @Override
        public void moveMediaItem(int currentIndex, int newIndex) {
        }

        @Override
        public void moveMediaItems(int fromIndex, int toIndex, int newIndex) {
        }

        @Override
        public void replaceMediaItem(int index, MediaItem mediaItem) {
        }

        @Override
        public void replaceMediaItems(int fromIndex, int toIndex,
                                      java.util.List<MediaItem> mediaItems) {
        }

        @Override
        public void removeMediaItem(int index) {
        }

        @Override
        public void removeMediaItems(int fromIndex, int toIndex) {
        }

        @Override
        public void clearMediaItems() {
        }

        // Release сессии не должен освобождать плеер моста: им владеет
        // PlayerBridge, а не MediaSession.
        @Override
        public void release() {
        }

        static final int[] HIDDEN_NAVIGATION_COMMANDS = {
            Player.COMMAND_SEEK_TO_PREVIOUS,
            Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM,
            Player.COMMAND_SEEK_TO_NEXT,
            Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM,
            Player.COMMAND_SEEK_TO_DEFAULT_POSITION,
        };

        @Override
        public Player.Commands getAvailableCommands() {
            return super.getAvailableCommands().buildUpon()
                    .removeAll(HIDDEN_NAVIGATION_COMMANDS)
                    .build();
        }
    }

    private static final Runnable TICKER = new Runnable() {
        @Override
        public void run() {
            if (player == null) return;
            updateBase();
            if (playing) {
                MAIN.postDelayed(this, 200);
            }
        }
    };

    private PlayerBridge() {}

    private static void updateBase() {
        ExoPlayer current = player;
        if (current == null) return;
        basePosition = Math.max(0, current.getCurrentPosition());
        baseTime = SystemClock.elapsedRealtime();
        long d = current.getDuration();
        if (d > 0 && d != C.TIME_UNSET) {
            durationMs = d;
        }
    }

    private static void ensureView(Activity activity) {
        if (playerView != null) return;
        // TextureView (surface_type=texture_view в player_overlay.xml) рисуется
        // в иерархии View поверх окна Slint, в отличие от отдельного SurfaceView.
        // Текстура PlayerView рисуется поверх Slint: non-null root нужен,
        // чтобы LayoutInflater корректно разрешил layout-параметры корня.
        ViewGroup contentRoot = activity.findViewById(android.R.id.content);
        playerView = (PlayerView) android.view.LayoutInflater.from(activity)
                .inflate(R.layout.player_overlay, contentRoot, false);
        playerView.setUseController(false);
        playerView.setBackgroundColor(Color.BLACK);
        // MEDIA-06: PlayerView лежит поверх окна Slint и перехватывает
        // касания, поэтому жесты обрабатываем здесь, а не в Slint.
        // Тап — контролы, двойной тап по половинам — ∓10 с (события в Rust).
        GestureDetector detector = new GestureDetector(
                activity, new GestureDetector.SimpleOnGestureListener() {
            @Override
            public boolean onSingleTapConfirmed(MotionEvent event) {
                pushMediaCommand(CMD_TOGGLE_CONTROLS, 0);
                return true;
            }

            @Override
            public boolean onDoubleTap(MotionEvent event) {
                float half = playerView.getWidth() / 2.0f;
                pushMediaCommand(CMD_SKIP, event.getX() < half ? -10_000L : 10_000L);
                return true;
            }
        });
        playerView.setOnTouchListener((view, event) -> detector.onTouchEvent(event));
        FrameLayout.LayoutParams params = new FrameLayout.LayoutParams(1, 1);
        params.gravity = Gravity.TOP | Gravity.START;
        activity.addContentView(playerView, params);
    }

    private static void releaseInternal() {
        MAIN.removeCallbacks(TICKER);
        if (playerView != null) {
            // Смена фильма/закрытие плеера: сначала отцепляем старый
            // ExoPlayer от PlayerView, затем освобождаем его.
            playerView.setPlayer(null);
        }
        if (player != null) {
            try {
                player.release();
            } catch (Exception ignored) {
            }
            player = null;
        }
    }

    private static final Player.Listener LISTENER = new Player.Listener() {
        @Override
        public void onPlaybackStateChanged(int state) {
            if (player == null) return;
            if (state == Player.STATE_ENDED) {
                long d = player.getDuration();
                if (d > 0 && d != C.TIME_UNSET) {
                    durationMs = d;
                }
                basePosition = durationMs;
                baseTime = SystemClock.elapsedRealtime();
                playing = false;
                ended = true;
            } else if (state == Player.STATE_READY) {
                long d = player.getDuration();
                if (d > 0 && d != C.TIME_UNSET) {
                    durationMs = d;
                }
            }
        }

        @Override
        public void onIsPlayingChanged(boolean isPlaying) {
            if (player == null) return;
            if (isPlaying) {
                basePosition = Math.max(0, player.getCurrentPosition());
                baseTime = SystemClock.elapsedRealtime();
                playing = true;
                MAIN.removeCallbacks(TICKER);
                MAIN.post(TICKER);
            } else {
                updateBase();
                playing = false;
            }
        }

        @Override
        public void onPlayerError(PlaybackException error) {
            playing = false;
        }
    };

    // ── Вызывается из Rust через JNI ────────────────────────────────────

    // Состояние (playing/basePosition/baseTime/durationMs/speed) обновляется
    // синхронно в вызывающем потоке: Rust сразу после команды читает его для
    // Anchor, а posted-лямбда лишь применяет команду к ExoPlayer в main-потоке.

    /** Человекочитаемое имя файла для заголовка медиа-уведомления. */
    private static String displayTitle(String uri) {
        try {
            String segment = Uri.parse(uri).getLastPathSegment();
            if (segment != null && !segment.isEmpty()) {
                return segment;
            }
        } catch (Exception ignored) {
        }
        int slash = uri.lastIndexOf('/');
        return slash >= 0 && slash + 1 < uri.length() ? uri.substring(slash + 1) : uri;
    }

    public static void load(final String uri) {
        durationMs = 0;
        basePosition = 0;
        baseTime = SystemClock.elapsedRealtime();
        playing = false;
        ended = false;
        speed = 1.0f;
        MAIN.post(() -> {
            Activity activity = NativeBridge.activity();
            if (activity == null) return;
            releaseInternal();
            // load() прячет PlayerView; следующий setBounds обязан применить
            // границы заново, даже если они совпадают с прежними.
            lastLeft = lastTop = lastWidth = lastHeight = -1;
            try {
                ExoPlayer created = new ExoPlayer.Builder(activity.getApplicationContext())
                        // MEDIA-04: audio focus (ExoPlayer сам паузит при
                        // потере фокуса и возобновляет при возврате) и пауза
                        // при отключении наушников (ACTION_AUDIO_BECOMING_NOISY).
                        .setAudioAttributes(new AudioAttributes.Builder()
                                .setUsage(C.USAGE_MEDIA)
                                .setContentType(C.AUDIO_CONTENT_TYPE_MOVIE)
                                .build(), true)
                        .setHandleAudioBecomingNoisy(true)
                        .build();
                created.addListener(LISTENER);
                created.setMediaItem(new MediaItem.Builder()
                        .setUri(uri)
                        .setMediaMetadata(new MediaMetadata.Builder()
                                .setTitle(displayTitle(uri))
                                .build())
                        .build());
                created.prepare();
                created.seekTo(0);
                ensureView(activity);
                playerView.setPlayer(created);
                playerView.setVisibility(View.GONE);
                player = created;
                // MEDIA-04: медиа-сессия/уведомление на актуальном плеере.
                PlaybackService.start(activity);
                PlaybackService.rebind(activity);
                MAIN.removeCallbacks(TICKER);
                MAIN.post(TICKER);
            } catch (Exception error) {
                releaseInternal();
            }
        });
    }

    public static void play() {
        final boolean restart = ended;
        if (restart) {
            basePosition = 0;
            ended = false;
        } else {
            basePosition = positionMs();
        }
        baseTime = SystemClock.elapsedRealtime();
        playing = true;
        MAIN.post(() -> {
            ExoPlayer current = player;
            if (current == null) {
                playing = false;
                return;
            }
            if (restart) {
                current.seekTo(0);
            }
            if (current.getPlaybackState() == Player.STATE_IDLE) {
                current.prepare();
            }
            current.setPlayWhenReady(true);
            // Сервисная сессия могла быть остановлена системой после долгой
            // паузы (таймаут foreground у MediaSessionService): поднимаем её.
            Activity activity = NativeBridge.activity();
            if (activity != null) {
                PlaybackService.start(activity);
            }
            MAIN.removeCallbacks(TICKER);
            MAIN.post(TICKER);
        });
    }

    public static void pause() {
        if (playing) {
            basePosition = positionMs();
        }
        baseTime = SystemClock.elapsedRealtime();
        playing = false;
        MAIN.post(() -> {
            ExoPlayer current = player;
            if (current == null) return;
            current.setPlayWhenReady(false);
        });
    }

    public static void seekTo(final long positionMs) {
        final long target = Math.max(0, positionMs);
        basePosition = target;
        baseTime = SystemClock.elapsedRealtime();
        ended = false;
        MAIN.post(() -> {
            ExoPlayer current = player;
            if (current == null) return;
            current.seekTo(target);
        });
    }

    public static void setSpeed(final float newSpeed) {
        float clamped = Math.max(0.25f, Math.min(2.0f, newSpeed));
        if (Math.abs(clamped - speed) < 0.0001f) {
            return;
        }
        if (playing) {
            basePosition = positionMs();
        }
        baseTime = SystemClock.elapsedRealtime();
        speed = clamped;
        MAIN.post(() -> {
            ExoPlayer current = player;
            if (current == null) return;
            try {
                current.setPlaybackParameters(new PlaybackParameters(clamped));
            } catch (Exception ignored) {
            }
        });
    }

    public static void setBounds(float x, float y, float width, float height) {
        MAIN.post(() -> {
            if (playerView == null) return;
            if (height <= 0.0f) {
                lastLeft = lastTop = lastWidth = lastHeight = -1;
                playerView.setVisibility(View.GONE);
                return;
            }
            Activity activity = NativeBridge.activity();
            if (activity == null) return;
            float density = activity.getResources().getDisplayMetrics().density;
            int left = Math.round(x * density);
            int top = Math.round(y * density);
            int pxWidth = Math.round(width * density);
            int pxHeight = Math.round(height * density);
            if (pxWidth <= 0) {
                pxWidth = activity.getResources().getDisplayMetrics().widthPixels - left * 2;
            }
            pxWidth = Math.max(1, pxWidth);
            pxHeight = Math.max(1, pxHeight);
            if (left == lastLeft && top == lastTop && pxWidth == lastWidth
                    && pxHeight == lastHeight && playerView.getVisibility() == View.VISIBLE) {
                return;
            }
            lastLeft = left;
            lastTop = top;
            lastWidth = pxWidth;
            lastHeight = pxHeight;
            FrameLayout.LayoutParams params = new FrameLayout.LayoutParams(pxWidth, pxHeight);
            params.gravity = Gravity.TOP | Gravity.START;
            params.leftMargin = left;
            params.topMargin = top;
            playerView.setLayoutParams(params);
            playerView.setVisibility(View.VISIBLE);
        });
    }

    /**
     * MEDIA-03: immersive-режим — системные бары скрыты до свайпа
     * (`BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE`, как в Kotlin). Границы видео
     * на весь экран присылает Rust через {@link #setBounds}.
     */
    public static void setFullscreen(final boolean on) {
        MAIN.post(() -> applyFullscreen(on));
    }

    private static void applyFullscreen(boolean on) {
        Activity activity = NativeBridge.activity();
        if (activity == null) return;
        Window window = activity.getWindow();
        View decor = window.getDecorView();
        WindowInsetsController controller = decor.getWindowInsetsController();
        if (on) {
            window.setDecorFitsSystemWindows(false);
            if (controller != null) {
                controller.setSystemBarsBehavior(
                        WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE);
                controller.hide(WindowInsets.Type.systemBars());
            } else {
                decor.setSystemUiVisibility(View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                        | View.SYSTEM_UI_FLAG_FULLSCREEN
                        | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                        | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                        | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                        | View.SYSTEM_UI_FLAG_LAYOUT_STABLE);
            }
        } else {
            if (controller != null) {
                controller.show(WindowInsets.Type.systemBars());
            } else {
                decor.setSystemUiVisibility(View.SYSTEM_UI_FLAG_VISIBLE);
            }
            window.setDecorFitsSystemWindows(true);
        }
    }

    public static void release() {
        playing = false;
        ended = false;
        durationMs = 0;
        basePosition = 0;
        baseTime = SystemClock.elapsedRealtime();
        speed = 1.0f;
        MAIN.post(() -> {
            applyFullscreen(false);
            Activity activity = NativeBridge.activity();
            if (activity != null) {
                PlaybackService.stop(activity);
            }
            releaseInternal();
            if (playerView != null) {
                playerView.setPlayer(null);
                ViewParent parent = playerView.getParent();
                if (parent instanceof ViewGroup) {
                    ((ViewGroup) parent).removeView(playerView);
                }
                playerView = null;
            }
            lastLeft = lastTop = lastWidth = lastHeight = -1;
        });
    }

    public static long positionMs() {
        long base = basePosition;
        if (playing) {
            long now = SystemClock.elapsedRealtime();
            long elapsed = Math.max(0, now - baseTime);
            long value = base + (long) (elapsed * (double) speed);
            long total = durationMs;
            if (total > 0 && value > total) {
                value = total;
            }
            return Math.max(0, value);
        }
        return Math.max(0, base);
    }

    public static long durationMs() {
        return durationMs;
    }

    public static boolean isPlaying() {
        return playing && player != null;
    }

    public static boolean isEnded() {
        return ended;
    }
}
