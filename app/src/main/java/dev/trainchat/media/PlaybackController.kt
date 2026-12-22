package dev.trainchat.media

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import androidx.annotation.OptIn
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.session.CommandButton
import androidx.media3.session.MediaSession
import dev.trainchat.MainActivity
import dev.trainchat.R
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Плеер живёт на уровне приложения, а не внутри PlayerScreen.
 *
 * Владелец ресурсов — [dev.trainchat.service.PlaybackService]: он держит
 * MediaSession и переводит процесс в foreground mediaPlayback, пока идёт
 * воспроизведение. [release] явно освобождает ExoPlayer и MediaSession
 * (кнопка «Стоп», завершение сервиса).
 */
object PlaybackController {

    @Volatile
    private var instance: ExoPlayer? = null

    @Volatile
    private var session: MediaSession? = null

    @Volatile
    var onStopRequested: (() -> Unit)? = null

    private val _generation = MutableStateFlow(0)

    /** Меняется после [release], чтобы UI пересоздал привязанный к плееру экран. */
    val generation: StateFlow<Int> = _generation.asStateFlow()

    private val _player = MutableStateFlow<ExoPlayer?>(null)

    /** Текущий активный плеер; null после освобождения сервисом или SystemUI Stop. */
    val player: StateFlow<ExoPlayer?> = _player.asStateFlow()

    /** Content generation bound to the prepared media item of the active player. */
    private val _preparedContent = MutableStateFlow<PreparedContent?>(null)
    val preparedContent: StateFlow<PreparedContent?> = _preparedContent.asStateFlow()

    data class PreparedContent(val uri: String, val contentGeneration: Long)

    fun markPrepared(player: ExoPlayer, uri: String, contentGeneration: Long) {
        synchronized(this) {
            if (instance === player) _preparedContent.value = PreparedContent(uri, contentGeneration)
        }
    }

    fun isPreparedFor(player: ExoPlayer?, uri: String?, contentGeneration: Long): Boolean {
        if (player == null || uri == null) return false
        return peek() === player && _preparedContent.value == PreparedContent(uri, contentGeneration)
    }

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
                /* handleAudioFocus = */
                true,
            )
            .setHandleAudioBecomingNoisy(true)
            .build()
            .also {
                instance = it
                _preparedContent.value = null
                _player.value = it
            }
    }

    /** Медиа-сессия для уведомления, шторки и экрана блокировки. */
    @OptIn(UnstableApi::class)
    fun mediaSession(context: Context): MediaSession = synchronized(this) {
        session ?: run {
            val appContext = context.applicationContext
            val openIntent = PendingIntent.getActivity(
                appContext,
                2,
                Intent(appContext, MainActivity::class.java).apply {
                    flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
                },
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
            val stopButton = CommandButton.Builder(CommandButton.ICON_STOP)
                .setPlayerCommand(Player.COMMAND_STOP)
                .setDisplayName(appContext.getString(R.string.player_stop_action))
                .setSlots(CommandButton.SLOT_BACK)
                .build()
            val callback = object : MediaSession.Callback {
                override fun onPlayerInteractionFinished(
                    session: MediaSession,
                    controllerInfo: MediaSession.ControllerInfo,
                    playerCommands: Player.Commands,
                ) {
                    if (playerCommands.containsAny(Player.COMMAND_STOP)) {
                        onStopRequested?.invoke()
                    }
                }
            }
            MediaSession.Builder(appContext, get(appContext))
                .setSessionActivity(openIntent)
                .setCallback(callback)
                .setMediaButtonPreferences(listOf(stopButton))
                .build()
                .also { session = it }
        }
    }

    fun peek(): ExoPlayer? = instance

    /** Освобождает ExoPlayer и MediaSession; повторный вызов безопасен. */
    fun release() {
        val oldSession: MediaSession?
        val oldPlayer: ExoPlayer?
        synchronized(this) {
            onStopRequested = null
            oldSession = session
            session = null
            oldPlayer = instance
            instance = null
            _preparedContent.value = null
            _player.value = null
            _generation.value += 1
        }
        runCatching { oldSession?.release() }
        runCatching { oldPlayer?.release() }
    }
}
