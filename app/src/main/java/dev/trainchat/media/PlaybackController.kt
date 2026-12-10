package dev.trainchat.media

import android.content.Context
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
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
        instance ?: ExoPlayer.Builder(context.applicationContext)
            // Звонок или системное уведомление со звуком должны ставить фильм
            // на паузу, а не играть «в трубку». Без этих флагов Media3 по
            // умолчанию не запрашивает audio focus и не реагирует на
            // отключение наушников (AUDIO_BECOMING_NOISY).
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(C.USAGE_MEDIA)
                    .setContentType(C.AUDIO_CONTENT_TYPE_MOVIE)
                    .build(),
                /* handleAudioFocus = */ true,
            )
            .setHandleAudioBecomingNoisy(true)
            .build()
            .also { instance = it }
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
