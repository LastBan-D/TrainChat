package dev.trainchat.sync

import dev.trainchat.chat.RoomTransport
import dev.trainchat.proto.Message
import dev.trainchat.proto.Ping
import dev.trainchat.proto.PlaybackAction
import dev.trainchat.proto.PlaybackAnchorMessage
import dev.trainchat.proto.PlaybackCommand
import dev.trainchat.proto.Pong
import dev.trainchat.util.bestEffort
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.withLock

/** Верхняя граница позиции воспроизведения (7 суток) для сетевых сообщений. */
internal const val MAX_POSITION_MS: Long = 604_800_000L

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
    private val transport: RoomTransport,
    private val scope: CoroutineScope,
    private val isHost: () -> Boolean,
    private val clockNanos: () -> Long = { System.nanoTime() },
    private val audioOffsetMs: () -> Long = { 0L },
    private val powerSaving: () -> Boolean = { false },
    private val drift: DriftController = DriftController(),
    /**
     * Реальное намерение плеера продолжать воспроизведение. Нужно после
     * реконнекта: `stop()` гасит флаг, а события плеера при этом не приходят,
     * поэтому пинги обязаны восстановиться из состояния плеера, а не из UI.
     */
    private val playbackActiveProvider: (() -> Boolean)? = null,
    /** Локальный id для подписи команд гостя. */
    private val localId: () -> String = { "" },
    /** Подписывает PlaybackCommand ключом установки (в тестах может быть identity). */
    private val commandContext: () -> Any? = { null },
    private val signCommand: suspend (PlaybackCommand) -> PlaybackCommand = { it },
) {

    private val offsets = ClockOffsetEstimator()
    private val playbackActive = MutableStateFlow(false)

    private val _remoteAnchor = MutableStateFlow<PlaybackAnchorMessage?>(null)
    val remoteAnchor: StateFlow<PlaybackAnchorMessage?> = _remoteAnchor.asStateFlow()

    /**
     * Счётчик принятых годных Pong. Пока смещение часов неизвестно, якорь
     * идущего хоста нельзя превратить в целевую позицию — гость ждёт первый
     * Pong. Наблюдатель этого счётчика может сразу пересчитать позицию, не
     * дожидаясь следующего якоря (при экономии энергии он раз в 8 с).
     *
     * Намеренно не сбрасывается в [stop]: важно само изменение значения,
     * а не его величина, поэтому между сессиями счётчик только растёт.
     */
    private val _pongCount = MutableStateFlow(0)
    val pongCount: StateFlow<Int> = _pongCount.asStateFlow()

    private val _commands = MutableSharedFlow<PlaybackCommand>(extraBufferCapacity = 16)

    /** Команды гостя, которые хост должен применить. */
    val commands: SharedFlow<PlaybackCommand> = _commands.asSharedFlow()

    private val commandLock = kotlinx.coroutines.sync.Mutex()
    private var connectionEpoch = 0L
    private var job: Job? = null
    private var pingJob: Job? = null

    /** nonce → момент отправки. Поздний Pong не должен пары с чужим пингом. */
    private val pendingPings = mutableMapOf<Long, Long>()
    private var nextPingNonce = 0L

    /** Момент получения последнего якоря и последнего локального действия. */
    private var anchorReceivedAtNanos: Long = Long.MIN_VALUE
    private val localChangeAtNanos = MutableStateFlow(Long.MIN_VALUE)

    /**
     * Гость сам поставил паузу из-за ухода в фон. Пока флаг стоит, якорь
     * хоста не должен молча включать воспроизведение: иначе настройка
     * «пауза в фоне» бесполезна, а телефон тратит батарею без зрителя.
     * Снимается при возвращении приложения на передний план.
     */
    @Volatile
    var backgroundPaused: Boolean = false

    /**
     * Гость локально поставлен на паузу (выдернуты наушники/потерян аудиофокус):
     * до подтверждения хоста (anchor playing=false) или явного Play ложный
     * playing=true anchor не должен снова включать звук.
     */
    @Volatile
    private var localPauseHold: Boolean = false

    // A verified, session-local command signature is already unique to the
    // request. Echo it in authenticated host anchors instead of inferring
    // acknowledgement solely from clocks with asymmetric BLE delays.
    private var pendingPauseSignature: String? = null
    private var pendingPauseAtNanos: Long = Long.MIN_VALUE
    private var appliedPauseSignature: String? = null

    @Volatile
    private var audioPaused = false

    fun holdAudioPause() {
        audioPaused = true
        invalidateRemoteAnchor()
    }

    fun resumeAudio() {
        audioPaused = false
        clearLocalPauseHold()
    }

    fun holdLocalPause() {
        val anchor = _remoteAnchor.value
        val confirmedPause = anchor != null && !anchor.playing
        if (localChangeAtNanos.value != Long.MIN_VALUE &&
            confirmedPause &&
            anchorReceivedAtNanos > localChangeAtNanos.value
        ) {
            // The host already confirmed the pause after our local action.
            return
        }
        localPauseHold = true
        pendingPauseSignature = null
        pendingPauseAtNanos = localChangeAtNanos.value
    }

    fun clearLocalPauseHold() {
        localPauseHold = false
        pendingPauseSignature = null
        pendingPauseAtNanos = Long.MIN_VALUE
    }

    fun start() {
        if (job != null) return
        job = scope.launch(start = CoroutineStart.UNDISPATCHED) {
            transport.incoming.collect { message -> handle(message) }
        }
        if (!isHost()) {
            // После реконнекта плеер мог всё это время играть: событий
            // onIsPlayingChanged не будет, поэтому восстанавливаем флаг сами.
            playbackActive.value = playbackActiveProvider?.invoke() ?: playbackActive.value
            startPinging()
        }
    }

    /** Калибровка нужна при просмотре и после локального действия без смещения часов. */
    fun setPlaybackActive(active: Boolean) {
        playbackActive.value = active
    }

    fun stop() {
        connectionEpoch++
        job?.cancel()
        pingJob?.cancel()
        job = null
        pingJob = null
        playbackActive.value = false
        offsets.reset()
        pendingPings.clear()
        // A pause command sent on the old connection may never be applied.
        // Keep the action timestamp so reconnect still rejects stale anchors.
        clearLocalPauseHold()
        appliedPauseSignature = null
        _remoteAnchor.value = null
        anchorReceivedAtNanos = Long.MIN_VALUE
    }

    /** Drop a stale anchor after media/room/player changes until a fresh one arrives. */
    fun invalidateRemoteAnchor() {
        // Do not clear localPauseHold/localChangeAtNanos here: a stale paused
        // anchor arriving after the context change must not release the hold.
        _remoteAnchor.value = null
        anchorReceivedAtNanos = Long.MIN_VALUE
    }

    /** Хост: сообщить всем текущую позицию. */
    suspend fun publish(positionMs: Long, playing: Boolean, appliedCommand: PlaybackCommand? = null) {
        if (!isHost()) return
        if (appliedCommand?.action == PlaybackAction.PAUSE) {
            appliedPauseSignature = appliedCommand.signature
        }
        transport.send(
            PlaybackAnchorMessage(
                positionMs = positionMs,
                hostTimeNanos = clockNanos(),
                playing = playing,
                appliedPauseSignature = appliedPauseSignature,
            ),
        )
    }

    /** Гость: попросить хоста выполнить действие. */
    suspend fun sendCommand(action: PlaybackAction, positionMs: Long): Boolean {
        if (isHost()) return false
        if (positionMs !in 0L..MAX_POSITION_MS) return false
        val epoch = connectionEpoch
        val context = commandContext()
        val localAction = localChangeAtNanos.value
        fun current() = !isHost() && epoch == connectionEpoch && context == commandContext()
        return commandLock.withLock {
            if (!current()) return@withLock false
            val signed = signCommand(PlaybackCommand(action = action, positionMs = positionMs, senderId = localId()))
            if (!current()) return@withLock false
            if (action == PlaybackAction.PAUSE && localPauseHold && pendingPauseAtNanos == localAction) {
                pendingPauseSignature = signed.signature
            }
            transport.send(signed)
            true
        }
    }

    /**
     * Гость сам перемотал или сменил play/pause: якорь, полученный до этого
     * действия, описывает старое состояние и больше не должен тянуть плеер
     * обратно, пока не придёт новый якорь от хоста.
     */
    fun noteLocalChange() {
        localChangeAtNanos.value = clockNanos()
    }

    /**
     * A corrective seek consumes this received anchor, but is not a user action.
     * A newer host anchor already in transit must remain eligible.
     */
    internal fun consumeRemoteAnchor() {
        anchorReceivedAtNanos = Long.MIN_VALUE
    }

    /** Есть якорь, полученный после последнего локального действия. */
    fun anchorIsFresh(): Boolean = !audioPaused &&
        !localPauseHold &&
        _remoteAnchor.value != null &&
        anchorReceivedAtNanos > localChangeAtNanos.value

    /**
     * Гость: посчитать, что делать с текущей позицией.
     * @param currentPositionMs позиция локального плеера.
     */
    fun correctionFor(currentPositionMs: Long): Correction? {
        if (currentPositionMs !in 0L..MAX_POSITION_MS) return null
        if (isHost() || !anchorIsFresh()) return null
        val anchor = _remoteAnchor.value ?: return null
        val targetMs = targetFor(anchor) ?: return null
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

    /** Conservative half-RTT bound plus rounding of the reported millisecond offset. */
    fun offsetUncertaintyMs(): Long? = offsets.uncertaintyNanos()?.let { it / 1_000_000 + 2 }

    /** Текущее расхождение с хостом в миллисекундах — для индикатора в плеере. */
    fun errorMsFor(currentPositionMs: Long): Long? {
        if (currentPositionMs !in 0L..MAX_POSITION_MS) return null
        if (isHost() || !anchorIsFresh()) return null
        val anchor = _remoteAnchor.value ?: return null
        val targetMs = targetFor(anchor) ?: return null
        return targetMs - currentPositionMs
    }

    /**
     * Цель по якорю. Смещение часов требуется только для идущего фильма:
     * на паузе время не идёт, и гость должен догнать позицию хоста сразу,
     * даже если Ping/Pong ещё ни разу не прошли (позднее подключение).
     */
    private fun targetFor(anchor: PlaybackAnchorMessage): Long? {
        val audio = audioOffsetMs().coerceIn(-MAX_POSITION_MS, MAX_POSITION_MS)
        val base = anchor.positionMs.coerceIn(0L, MAX_POSITION_MS)
        return if (anchor.playing) {
            val offset = offsets.offsetNanos() ?: return null
            // Защита от переполнения Long при абсурдных метках времени/позиции.
            val delta = runCatching {
                Math.subtractExact(Math.addExact(clockNanos(), offset), anchor.hostTimeNanos)
            }.getOrDefault(0L)
            val elapsedMs = (delta / 1_000_000L).coerceIn(-MAX_POSITION_MS, MAX_POSITION_MS)
            (base + elapsedMs + audio).coerceIn(0L, MAX_POSITION_MS)
        } else {
            (base + audio).coerceIn(0L, MAX_POSITION_MS)
        }
    }

    fun sampleCount(): Int = offsets.sampleCount()

    private suspend fun handle(message: Message) {
        when (message) {
            is PlaybackAnchorMessage -> if (!isHost()) {
                if (message.positionMs !in 0L..MAX_POSITION_MS) return
                acceptAnchor(message)
            }

            is PlaybackCommand -> if (isHost()) {
                if (message.positionMs !in 0L..MAX_POSITION_MS) return
                _commands.emit(message)
            }

            is Pong -> handlePong(message)

            else -> Unit
        }
    }

    private fun acceptAnchor(message: PlaybackAnchorMessage) {
        val signature = pendingPauseSignature
        val confirmed = localPauseHold && signature != null && message.appliedPauseSignature == signature
        if (confirmed) {
            // This anchor is causally after the pause even if the estimated
            // host clock is ahead. Do not discard a newer local seek/action.
            if (localChangeAtNanos.value == pendingPauseAtNanos) localChangeAtNanos.value = Long.MIN_VALUE
            clearLocalPauseHold()
        }
        if (audioPaused && message.playing) return
        if (localPauseHold && (message.playing || message.appliedPauseSignature != null)) return
        // Legacy anchors without a causal acknowledgement keep the existing
        // conservative clock-based freshness test.
        if (!isAnchorFreshAfterLocalAction(message.hostTimeNanos, localChangeAtNanos.value, offsets.offsetNanos())) return
        if (localPauseHold) clearLocalPauseHold()
        anchorReceivedAtNanos = clockNanos()
        _remoteAnchor.value = message
    }

    private fun handlePong(message: Pong) {
        // Игнорируем Pong от liveness/heartbeat и от чужих пингов.
        val sentAt = pendingPings.remove(message.nonce) ?: return
        val receivedAt = clockNanos()
        val elapsed = receivedAt - sentAt
        if (elapsed < 0L || elapsed > PENDING_PING_TTL_NANOS) return
        val offset = try {
            (Math.addExact(Math.subtractExact(message.receivedAtNanos, sentAt), Math.subtractExact(message.sentAtNanos, receivedAt))) / 2
        } catch (_: ArithmeticException) {
            return
        }
        offsets.add(offset, uncertaintyNanos = elapsed / 2)
        _pongCount.update { it + 1 }
    }

    private fun needsPing(playing: Boolean, localChange: Long): Boolean = playing ||
        (localChange != Long.MIN_VALUE && offsets.offsetNanos() == null)

    private fun startPinging() {
        pingJob = scope.launch {
            val pingNeeded = combine(playbackActive, localChangeAtNanos, ::needsPing)
            while (true) {
                pingNeeded.first { it }

                while (needsPing(playbackActive.value, localChangeAtNanos.value)) {
                    val nonce = nextPingNonce++
                    val sentAt = clockNanos()
                    pendingPings[nonce] = sentAt
                    bestEffort {
                        transport.send(Ping(nonce = nonce, sentAtNanos = sentAt))
                    }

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

    companion object {
        const val PING_INTERVAL_MS = 2_000L
        const val POWER_SAVE_PING_MS = 30_000L
        const val POWER_SAVE_DEAD_ZONE_MS = 90L
        const val PENDING_PING_TTL_NANOS = 60_000_000_000L
    }
}

/**
 * True when an anchor is not older than the last local action by host clock.
 * Without a local action any anchor is acceptable. After a local action an
 * unknown or overflowing offset cannot prove freshness, so the anchor is
 * rejected (fail closed).
 */
internal fun isAnchorFreshAfterLocalAction(
    anchorHostTimeNanos: Long,
    localChangeAtNanos: Long,
    offsetNanos: Long?,
): Boolean {
    if (localChangeAtNanos == Long.MIN_VALUE) return true
    val offset = offsetNanos ?: return false
    val localChangeHostTime = runCatching { Math.addExact(localChangeAtNanos, offset) }.getOrNull() ?: return false
    return anchorHostTimeNanos >= localChangeHostTime
}
