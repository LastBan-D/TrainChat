package dev.trainchat.sync

import dev.trainchat.chat.ChatTransport
import dev.trainchat.proto.Message
import dev.trainchat.proto.Ping
import dev.trainchat.proto.PlaybackAnchorMessage
import dev.trainchat.proto.PlaybackAction
import dev.trainchat.proto.PlaybackCommand
import dev.trainchat.proto.Pong
import dev.trainchat.util.bestEffort
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

/** Что должен сделать гостевой плеер по итогам сверки. */
data class Correction(
    val seekToMs: Long? = null,
    val speed: Double? = null,
)

/**
 * Синхронизация воспроизведения: хост публикует якоря, гость подстраивается.
 *
 * Якорь — это «в момент hostTimeNanos мы были на positionMs». Гость считает
 * целевую позицию сам, поэтому потеря одного пакета ничего не ломает.
 */
class SyncEngine(
    private val transport: ChatTransport,
    private val scope: CoroutineScope,
    private val isHost: () -> Boolean,
    private val clockNanos: () -> Long = { System.nanoTime() },
    private val audioOffsetMs: () -> Long = { 0L },
    private val powerSaving: () -> Boolean = { false },
    private val drift: DriftController = DriftController(),
) {

    private val offsets = ClockOffsetEstimator()
    private val playbackActive = MutableStateFlow(false)

    private val _remoteAnchor = MutableStateFlow<PlaybackAnchorMessage?>(null)
    val remoteAnchor: StateFlow<PlaybackAnchorMessage?> = _remoteAnchor.asStateFlow()

    private val _commands = MutableSharedFlow<PlaybackCommand>(extraBufferCapacity = 16)
    /** Команды гостя, которые хост должен применить. */
    val commands: SharedFlow<PlaybackCommand> = _commands.asSharedFlow()

    private var job: Job? = null
    private var pingJob: Job? = null

    /** nonce → момент отправки. Поздний Pong не должен пары с чужим пингом. */
    private val pendingPings = mutableMapOf<Long, Long>()

    /** Момент получения последнего якоря и последнего локального действия. */
    private var anchorReceivedAtNanos: Long = Long.MIN_VALUE
    private var localChangeAtNanos: Long = Long.MIN_VALUE

    fun start() {
        if (job != null) return
        job = scope.launch {
            transport.incoming.collect { message -> handle(message) }
        }
        if (!isHost()) startPinging()
    }

    /** Пинги нужны только во время просмотра — иначе это лишние просыпания радио. */
    fun setPlaybackActive(active: Boolean) {
        playbackActive.value = active
    }

    fun stop() {
        job?.cancel()
        pingJob?.cancel()
        job = null
        pingJob = null
        playbackActive.value = false
        offsets.reset()
        pendingPings.clear()
        _remoteAnchor.value = null
        anchorReceivedAtNanos = Long.MIN_VALUE
        localChangeAtNanos = Long.MIN_VALUE
    }

    /** Хост: сообщить всем текущую позицию. */
    suspend fun publish(positionMs: Long, playing: Boolean) {
        if (!isHost()) return
        transport.send(
            PlaybackAnchorMessage(
                positionMs = positionMs,
                hostTimeNanos = clockNanos(),
                playing = playing,
            ),
        )
    }

    /** Гость: попросить хоста выполнить действие. */
    suspend fun sendCommand(action: PlaybackAction, positionMs: Long) {
        if (isHost()) return
        transport.send(PlaybackCommand(action = action, positionMs = positionMs))
    }

    /**
     * Гость сам перемотал или сменил play/pause: якорь, полученный до этого
     * действия, описывает старое состояние и больше не должен тянуть плеер
     * обратно, пока не придёт новый якорь от хоста.
     */
    fun noteLocalChange() {
        localChangeAtNanos = clockNanos()
    }

    /** Есть якорь, полученный после последнего локального действия. */
    fun anchorIsFresh(): Boolean =
        _remoteAnchor.value != null && anchorReceivedAtNanos > localChangeAtNanos

    /**
     * Гость: посчитать, что делать с текущей позицией.
     * @param currentPositionMs позиция локального плеера.
     */
    fun correctionFor(currentPositionMs: Long): Correction? {
        if (isHost()) return null
        if (!anchorIsFresh()) return null
        val anchor = _remoteAnchor.value ?: return null
        val offset = offsets.offsetNanos() ?: return null

        // На паузе время не идёт: цель — ровно позиция хоста, без elapsed.
        val targetMs = if (anchor.playing) {
            val elapsedMs = (clockNanos() + offset - anchor.hostTimeNanos) / 1_000_000
            maxOf(0L, anchor.positionMs + elapsedMs + audioOffsetMs())
        } else {
            maxOf(0L, anchor.positionMs + audioOffsetMs())
        }
        val errorMs = targetMs - currentPositionMs

        // В режиме экономии не дёргаем плеер из-за мелочей.
        if (powerSaving() && kotlin.math.abs(errorMs) < POWER_SAVE_DEAD_ZONE_MS) {
            return null
        }

        if (!anchor.playing) {
            // Скорость на паузе не регулируем: только догоняем позицию.
            return when (drift.decide(errorMs)) {
                DriftDecision.Keep -> null
                else -> Correction(seekToMs = targetMs)
            }
        }

        return when (val decision = drift.decide(errorMs)) {
            DriftDecision.Keep -> null
            DriftDecision.Seek -> Correction(seekToMs = targetMs)
            is DriftDecision.AdjustSpeed -> Correction(speed = decision.speed)
        }
    }

    /** Смещение часов в миллисекундах — для экрана диагностики. */
    fun offsetMs(): Long? = offsets.offsetNanos()?.div(1_000_000)

    /** Текущее расхождение с хостом в миллисекундах — для индикатора в плеере. */
    fun errorMsFor(currentPositionMs: Long): Long? {
        if (isHost()) return null
        if (!anchorIsFresh()) return null
        val anchor = _remoteAnchor.value ?: return null
        val offset = offsets.offsetNanos() ?: return null
        val targetMs = if (anchor.playing) {
            val elapsedMs = (clockNanos() + offset - anchor.hostTimeNanos) / 1_000_000
            maxOf(0L, anchor.positionMs + elapsedMs + audioOffsetMs())
        } else {
            maxOf(0L, anchor.positionMs + audioOffsetMs())
        }
        return targetMs - currentPositionMs
    }

    fun sampleCount(): Int = offsets.sampleCount()

    private suspend fun handle(message: Message) {
        when (message) {
            is PlaybackAnchorMessage -> if (!isHost()) {
                anchorReceivedAtNanos = clockNanos()
                _remoteAnchor.value = message
            }

            is PlaybackCommand -> if (isHost()) _commands.emit(message)

            is Pong -> {
                // Игнорируем Pong от liveness/heartbeat и от чужих пингов.
                val sentAt = pendingPings.remove(message.nonce) ?: return
                val receivedAt = clockNanos()
                val hostReceived = message.receivedAtNanos
                val hostSent = message.sentAtNanos
                val offset = ((hostReceived - sentAt) + (hostSent - receivedAt)) / 2
                offsets.add(offset)
            }

            else -> Unit
        }
    }

    private fun startPinging() {
        pingJob = scope.launch {
            var nonce = 0L
            while (true) {
                // Ждём начала воспроизведения, а не опрашиваем флаг таймером.
                playbackActive.first { it }

                while (playbackActive.value) {
                    val sentAt = clockNanos()
                    pendingPings[nonce] = sentAt
                    bestEffort {
                        transport.send(Ping(nonce = nonce, sentAtNanos = sentAt))
                    }
                    nonce++

                    // Не копим nonce, если Pong потерялся.
                    if (pendingPings.size > 16) {
                        val cutoff = clockNanos() - PENDING_PING_TTL_NANOS
                        pendingPings.entries.removeAll { it.value < cutoff }
                    }

                    delay(if (powerSaving()) POWER_SAVE_PING_MS else PING_INTERVAL_MS)
                }
            }
        }
    }

    private companion object {
        const val PING_INTERVAL_MS = 2_000L
        const val POWER_SAVE_PING_MS = 30_000L
        const val POWER_SAVE_DEAD_ZONE_MS = 120L
        const val PENDING_PING_TTL_NANOS = 60_000_000_000L
    }
}
