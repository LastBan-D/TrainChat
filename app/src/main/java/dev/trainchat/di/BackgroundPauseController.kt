package dev.trainchat.di

import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.ProcessLifecycleOwner
import androidx.media3.exoplayer.ExoPlayer
import dev.trainchat.media.RemoteControlGuard
import dev.trainchat.sync.SyncEngine

/** События жизненного цикла приложения (не отдельного экрана). */
enum class AppLifecycleEvent { STOP, START }

enum class BackgroundPauseAction { NONE, PAUSE, RESET }

/**
 * Глобальная «пауза в фоне»: реагирует на сворачивание всего приложения,
 * а не на уход с экрана PlayerScreen. При возврате сбрасывает флаг
 * фоновой паузы, не возобновляя воспроизведение самовольно.
 */
internal class BackgroundPauseController(
    private val sync: SyncEngine,
    private val player: () -> ExoPlayer?,
    private val settingEnabled: () -> Boolean,
    private val lifecycle: Lifecycle = ProcessLifecycleOwner.get().lifecycle,
) {
    private val observer = LifecycleEventObserver { _, event ->
        when (event) {
            Lifecycle.Event.ON_STOP -> handle(AppLifecycleEvent.STOP)
            Lifecycle.Event.ON_START -> handle(AppLifecycleEvent.START)
            else -> Unit
        }
    }

    fun start() {
        lifecycle.addObserver(observer)
    }

    fun stop() {
        lifecycle.removeObserver(observer)
    }

    internal fun handle(event: AppLifecycleEvent) {
        val current = player()
        when (decideBackgroundPause(event, settingEnabled(), current != null)) {
            BackgroundPauseAction.PAUSE -> {
                // Ушли в фон/на звонок — ставим на паузу. Это локальная пауза:
                // хосту она уходить не должна, синхронизация не должна её
                // снимать до возврата в UI. Флаг ставим и при буферизации:
                // playWhenReady уже true, и хост своим play() иначе запустил бы
                // звук в кармане.
                sync.backgroundPaused = true
                if (current != null && (current.playWhenReady || current.isPlaying)) {
                    RemoteControlGuard.markRemoteChange(
                        current.currentPosition,
                        kind = RemoteControlGuard.Kind.PLAY_STATE,
                    )
                    current.pause()
                }
            }
            BackgroundPauseAction.RESET -> sync.backgroundPaused = false
            BackgroundPauseAction.NONE -> Unit
        }
    }
}

internal fun decideBackgroundPause(
    event: AppLifecycleEvent,
    settingEnabled: Boolean,
    hasPlayer: Boolean,
): BackgroundPauseAction = when (event) {
    AppLifecycleEvent.START -> BackgroundPauseAction.RESET
    AppLifecycleEvent.STOP -> if (settingEnabled && hasPlayer) {
        BackgroundPauseAction.PAUSE
    } else {
        BackgroundPauseAction.NONE
    }
}
