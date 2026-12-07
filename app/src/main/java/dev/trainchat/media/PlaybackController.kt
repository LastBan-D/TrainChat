package dev.trainchat.media

import android.content.Context
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.session.MediaSession

/**
 * Плеер живёт на уровне приложения, а не внутри PlayerScreen.
 *
 * Иначе переход в чат уничтожал composable, `onDispose` освобождал ExoPlayer,
 * а при возврате фильм начинался сначала. Теперь при повторном открытии
 * экрана тот же плеер просто прикрепляется к новому PlayerView.
 */
object PlaybackController {

    @Volatile
    private var instance: ExoPlayer? = null

    @Volatile
    private var session: MediaSession? = null

    fun get(context: Context): ExoPlayer = synchronized(this) {
        instance ?: ExoPlayer.Builder(context.applicationContext).build().also { instance = it }
    }

    /** Медиа-сессия для уведомления и экрана блокировки. */
    fun mediaSession(context: Context): MediaSession = synchronized(this) {
        session ?: MediaSession.Builder(context.applicationContext, get(context))
            .build()
            .also { session = it }
    }

    fun peek(): ExoPlayer? = instance

    fun release() {
        synchronized(this) {
            session?.release()
            session = null
            instance?.release()
            instance = null
        }
    }
}
