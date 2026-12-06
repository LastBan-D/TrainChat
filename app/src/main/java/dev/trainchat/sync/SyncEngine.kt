package dev.trainchat.sync

import dev.trainchat.chat.ChatTransport
import dev.trainchat.proto.Message
import dev.trainchat.proto.Ping
import dev.trainchat.proto.PlaybackAnchorMessage
import dev.trainchat.proto.PlaybackAction
import dev.trainchat.proto.PlaybackCommand
import dev.trainchat.proto.MovieHash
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

    private val _peerMovieHash = MutableStateFlow<String?>(null)
    /** SHA-256 фильма собеседника — чтобы предупредить о разных файлах. */
    val peerMovieHash: StateFlow<String?> = _peerMovieHash.asStateFlow()

    private var job: Job? = null
    private var pingJob: Job? = null
    private var pendingPingNanos: Long? = null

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
        _peerMovieHash.value = null
        offsets.reset()
        _remoteAnchor.value = null
    }

    /** Хост: сообщить всем текущую позицию. */
    suspend fun publish(positionMs: Long, playing: Boolean, fileHash: String? = null) {
        if (!isHost()) return
        transport.send(
            PlaybackAnchorMessage(
                positionMs = positionMs,
                hostTimeNanos = clockNanos(),
                playing = playing,
                fileHash = fileHash,
            ),
        )
    }

    /** Гость: попросить хоста выполнить действие. */
    suspend fun sendCommand(action: PlaybackAction, positionMs: Long) {
        if (isHost()) return
        transport.send(PlaybackCommand(action = action, positionMs = positionMs))
    }

    /** Сообщить собеседнику SHA-256 выбранного фильма. */
    suspend fun sendMovieHash(sha256: String) {
        transport.send(MovieHash(sha256 = sha256))
    }

    /**
     * Гость: посчитать, что делать с текущей позицией.
     * @param currentPositionMs позиция локального плеера.
     */
    fun correctionFor(currentPositionMs: Long): Correction? {
        if (isHost()) return null
        val anchor = _remoteAnchor.value ?: return null
        val offset = offsets.offsetNanos() ?: return null

        if (!anchor.playing) return null

        val elapsedMs = (clockNanos() + offset - anchor.hostTimeNanos) / 1_000_000
        val targetMs = anchor.positionMs + elapsedMs + audioOffsetMs()
        val errorMs = targetMs - currentPositionMs

        // В режиме экономии не дёргаем плеер из-за мелочей.
        if (powerSaving() && kotlin.math.abs(errorMs) < POWER_SAVE_DEAD_ZONE_MS) {
            return null
        }

        return when (val decision = drift.decide(errorMs)) {
            DriftDecision.Keep -> null
            DriftDecision.Seek -> Correction(seekToMs = targetMs)
            is DriftDecision.AdjustSpeed -> Correction(speed = decision.speed)
        }
    }

    /** Смещение часов в миллисекундах — для экрана диагностики. */
    fun offsetMs(): Long? = offsets.offsetNanos()?.div(1_000_000)

    fun sampleCount(): Int = offsets.sampleCount()

    private suspend fun handle(message: Message) {
        when (message) {
            is PlaybackAnchorMessage -> if (!isHost()) _remoteAnchor.value = message

            is PlaybackCommand -> if (isHost()) _commands.emit(message)

            is MovieHash -> _peerMovieHash.value = message.sha256

            is Pong -> {
                val sentAt = pendingPingNanos ?: return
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
                    pendingPingNanos = clockNanos()
                    bestEffort {
                        transport.send(
                            Ping(nonce = nonce++, sentAtNanos = pendingPingNanos ?: clockNanos()),
                        )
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
    }
}
