package dev.trainchat.app;

import android.app.Activity;
import android.graphics.Color;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewParent;
import android.widget.FrameLayout;

import androidx.media3.common.C;
import androidx.media3.common.MediaItem;
import androidx.media3.common.PlaybackParameters;
import androidx.media3.common.Player;
import androidx.media3.common.PlaybackException;
import androidx.media3.exoplayer.ExoPlayer;
import androidx.media3.ui.PlayerView;

/**
 * Тонкая обёртка над Media3 ExoPlayer. Все вызовы ExoPlayer выполняются в
 * главном потоке; Rust опрашивает позицию через volatile-кэш.
 */
public final class PlayerBridge {
    private static final Handler MAIN = new Handler(Looper.getMainLooper());

    private static ExoPlayer player;
    private static PlayerView playerView;

    private static volatile long durationMs = 0;
    private static volatile boolean playing = false;
    private static volatile boolean ended = false;
    private static volatile long basePosition = 0;
    private static volatile long baseTime = 0;
    private static volatile float speed = 1.0f;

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
        playerView = (PlayerView) android.view.LayoutInflater.from(activity)
                .inflate(R.layout.player_overlay, null);
        playerView.setUseController(false);
        playerView.setBackgroundColor(Color.BLACK);
        FrameLayout.LayoutParams params = new FrameLayout.LayoutParams(1, 1);
        params.gravity = Gravity.TOP | Gravity.START;
        activity.addContentView(playerView, params);
    }

    private static void releaseInternal() {
        MAIN.removeCallbacks(TICKER);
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

    public static void load(final String uri) {
        MAIN.post(() -> {
            Activity activity = NativeBridge.activity();
            if (activity == null) return;
            releaseInternal();
            durationMs = 0;
            basePosition = 0;
            baseTime = SystemClock.elapsedRealtime();
            playing = false;
            ended = false;
            speed = 1.0f;
            try {
                player = new ExoPlayer.Builder(activity.getApplicationContext()).build();
                player.addListener(LISTENER);
                player.setMediaItem(MediaItem.fromUri(uri));
                player.prepare();
                player.seekTo(0);
                ensureView(activity);
                playerView.setPlayer(player);
                playerView.setVisibility(View.GONE);
                MAIN.removeCallbacks(TICKER);
                MAIN.post(TICKER);
            } catch (Exception error) {
                releaseInternal();
            }
        });
    }

    public static void play() {
        MAIN.post(() -> {
            if (player == null) return;
            if (ended) {
                player.seekTo(0);
                ended = false;
                basePosition = 0;
            }
            if (player.getPlaybackState() == Player.STATE_IDLE) {
                player.prepare();
            }
            basePosition = Math.max(0, player.getCurrentPosition());
            baseTime = SystemClock.elapsedRealtime();
            player.setPlayWhenReady(true);
            playing = true;
            MAIN.removeCallbacks(TICKER);
            MAIN.post(TICKER);
        });
    }

    public static void pause() {
        MAIN.post(() -> {
            if (player == null) return;
            updateBase();
            player.setPlayWhenReady(false);
            playing = false;
        });
    }

    public static void seekTo(final long positionMs) {
        MAIN.post(() -> {
            if (player == null) return;
            long target = Math.max(0, positionMs);
            player.seekTo(target);
            basePosition = target;
            baseTime = SystemClock.elapsedRealtime();
            ended = false;
        });
    }

    public static void setSpeed(final float newSpeed) {
        MAIN.post(() -> {
            float clamped = Math.max(0.25f, Math.min(2.0f, newSpeed));
            speed = clamped;
            if (player == null) return;
            updateBase();
            try {
                player.setPlaybackParameters(new PlaybackParameters(clamped));
            } catch (Exception ignored) {
            }
        });
    }

    public static void setBounds(float x, float y, float width, float height) {
        MAIN.post(() -> {
            if (playerView == null) return;
            if (height <= 0.0f) {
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
            FrameLayout.LayoutParams params = new FrameLayout.LayoutParams(
                    Math.max(1, pxWidth), Math.max(1, pxHeight));
            params.gravity = Gravity.TOP | Gravity.START;
            params.leftMargin = left;
            params.topMargin = top;
            playerView.setLayoutParams(params);
            playerView.setVisibility(View.VISIBLE);
        });
    }

    public static void release() {
        MAIN.post(() -> {
            releaseInternal();
            if (playerView != null) {
                playerView.setPlayer(null);
                ViewParent parent = playerView.getParent();
                if (parent instanceof ViewGroup) {
                    ((ViewGroup) parent).removeView(playerView);
                }
                playerView = null;
            }
            playing = false;
            ended = false;
            durationMs = 0;
            basePosition = 0;
            speed = 1.0f;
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
