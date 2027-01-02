package dev.trainchat.crypto

import dev.trainchat.diag.DiagnosticsLog
import dev.trainchat.diag.TransferProbe
import dev.trainchat.model.Role
import dev.trainchat.transport.FrameChannel
import dev.trainchat.transport.Link
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout

enum class SecureChannelState {
    Idle,
    Handshaking,
    Ready,
    Failed,
    Closed,
}

class SecureChannelException(message: String, cause: Throwable? = null) : Exception(message, cause)

/**
 * Шифрованный канал поверх любого [FrameChannel].
 *
 * 1. Рукопожатие: PSK-аутентифицированный обмен эфемерными ключами ECDH.
 * 2. Ключи: HKDF-SHA256(PSK, ECDH-секрет) → по ключу на направление.
 * 3. Кадры: AES-256-GCM, nonce = счётчик направления. Счётчик не передаётся,
 *    поэтому повтор или перестановка кадра не расшифруются.
 *
 * Для протокола выше это просто ещё один [FrameChannel] — сообщения и чат
 * не знают, что данные шифруются.
 */
class SecureChannel(
    private val raw: FrameChannel,
    private val psk: ByteArray,
    private val role: Role,
    private val scope: CoroutineScope,
    private val timeout: Duration = 5.seconds,
    private val workDispatcher: CoroutineDispatcher = Dispatchers.Default,
) : FrameChannel {

    private val _state = MutableStateFlow(SecureChannelState.Idle)
    val state: StateFlow<SecureChannelState> = _state.asStateFlow()

    // Ограниченная очередь: медленный потребитель притормаживает расшифровку,
    // а обратное давление BLE — отправителя. Без лимита поток кадров мог съесть память.
    private val frames = Channel<ByteArray>(capacity = 64)
    override val incoming: Flow<ByteArray> = frames.receiveAsFlow()

    private val sendMutex = Mutex()
    private val lifecycleMutex = Mutex()
    private var sendKey: ByteArray = ByteArray(0)
    private var receiveKey: ByteArray = ByteArray(0)
    private var sendCounter: Long = 0
    private var receiveCounter: Long = 0
    private var decryptJob: Job? = null

    /** SHA-256 транскрипта рукопожатия: привязывает proof Hello к этой сессии. */
    @Volatile
    private var binding: ByteArray = ByteArray(0)

    fun channelBinding(): ByteArray = if (_state.value == SecureChannelState.Ready) binding.copyOf() else ByteArray(0)

    private suspend fun beginHandshake() {
        lifecycleMutex.withLock {
            if (_state.value == SecureChannelState.Closed) throw java.io.IOException("канал закрыт")
            check(_state.value == SecureChannelState.Idle) { "рукопожатие уже начато" }
            _state.value = SecureChannelState.Handshaking
        }
    }

    suspend fun handshake() {
        beginHandshake()
        runCatching {
            // Криптография — не для главного потока.
            val keys = withTimeout(timeout) {
                withContext(workDispatcher) { exchange() }
            }
            lifecycleMutex.withLock {
                // close() мог выполниться, пока шёл ECDH: не публикуем Ready
                // после Closed и не оставляем ключи в куче.
                if (_state.value != SecureChannelState.Handshaking) {
                    keys.first.fill(0)
                    keys.second.fill(0)
                    binding.fill(0)
                    throw java.io.IOException("канал закрыт во время рукопожатия")
                }
                sendKey = keys.first
                receiveKey = keys.second
                _state.value = SecureChannelState.Ready
                DiagnosticsLog.add("шифрование: канал готов (${role.name})")
                decryptJob = scope.launch(workDispatcher) { decryptLoop() }
            }
        }.onFailure { error ->
            when (error) {
                is TimeoutCancellationException -> failTimeout(error)
                is CancellationException -> throw error
                else -> failHandshake(error)
            }
        }
    }

    private suspend fun failTimeout(timeoutError: TimeoutCancellationException): Nothing {
        currentCoroutineContext().ensureActive()
        lifecycleMutex.withLock {
            if (_state.value != SecureChannelState.Closed) _state.value = SecureChannelState.Failed
        }
        DiagnosticsLog.add("шифрование: таймаут ${timeout.inWholeSeconds} с (${role.name})")
        throw SecureChannelException("таймаут рукопожатия", timeoutError)
    }

    private suspend fun failHandshake(error: Throwable): Nothing {
        lifecycleMutex.withLock {
            if (_state.value != SecureChannelState.Closed) _state.value = SecureChannelState.Failed
        }
        val detail = error.javaClass.simpleName
        DiagnosticsLog.add("шифрование: ошибка (${role.name}): $detail")
        throw SecureChannelException("рукопожатие не удалось: $detail", error)
    }

    @Suppress("TooGenericExceptionCaught") // Every post-seal write failure invalidates the implicit nonce.
    override suspend fun send(payload: ByteArray) {
        check(_state.value == SecureChannelState.Ready) { "канал не готов" }
        sendMutex.withLock {
            // Повторная проверка под мьютексом: close() мог успеть выставить
            // Closed и занулить ключи, пока этот send ждал мьютекс. Без неё
            // кадр шифровался бы нулевым ключом. Счётчик nonce увеличивается
            // в seal(); если отмена придёт между шифрованием и записью,
            // счётчик уйдёт вперёд, но канал уже разрывается. Держать запись
            // NonCancellable нельзя — зависший получатель навсегда занимает
            // поток и слот сессии; зависшую запись разрывает таймер BleLink.
            check(_state.value == SecureChannelState.Ready) { "канал не готов" }
            check(sendKey.size == 32 && sendKey.any { it != 0.toByte() }) { "канал закрыт" }
            val started = TransferProbe.begin()
            val frame = seal(payload)
            TransferProbe.end(TransferProbe.Phase.SEAL, payload.size, started)
            try {
                raw.send(frame)
            } catch (error: Exception) {
                // Sealing committed the implicit nonce. Even cancellation before
                // the first byte leaves delivery ambiguous; never reuse this
                // channel or advance to another frame after that point.
                withContext(kotlinx.coroutines.NonCancellable) {
                    _state.compareAndSet(SecureChannelState.Ready, SecureChannelState.Failed)
                    decryptJob?.cancel()
                    failClosed(error, "ошибка записи")
                }
                throw error
            }
        }
    }

    suspend fun close() {
        // Cancellation-safe teardown: zeroing keys must run even when the
        // caller is a cancelled coroutine (peer job finally).
        withContext(kotlinx.coroutines.NonCancellable) {
            lifecycleMutex.withLock {
                _state.value = SecureChannelState.Closed
                // Дожидаемся расшифровки: иначе она может читать ключ, который мы
                // уже занулили, и после Closed выставит Failed.
                decryptJob?.cancelAndJoin()
                frames.close()
                // Ключи больше не нужны: зануляем, чтобы не оставались в куче.
                // Лок держим, чтобы не перепутать с идущей отправкой.
                sendMutex.withLock {
                    sendKey.fill(0)
                    receiveKey.fill(0)
                    binding.fill(0)
                }
            }
        }
    }

    /**
     * Кадр рукопожатия. Закрытие потока — это обычный сетевой обрыв, а не
     * «неверный ключ»: превращаем молчаливый конец потока в IOException,
     * чтобы ConnectionManager отнёс его к временным ошибкам и повторил.
     */
    private suspend fun awaitFrame(expected: String): ByteArray = raw.incoming.firstOrNull()
        ?: throw java.io.IOException("канал закрыт собеседником до $expected")

    private suspend fun exchange(): Pair<ByteArray, ByteArray> {
        val keyPair = CryptoPrimitives.generateEphemeralKeyPair()
        val myPublic = CryptoPrimitives.encodePublicPoint(keyPair.public as java.security.interfaces.ECPublicKey)

        val peerPublicBytes = when (role) {
            Role.GUEST -> {
                DiagnosticsLog.add("шифрование: гость отправляет INIT")
                raw.send(Handshake.init(myPublic, psk))
                val response = Handshake.parse(awaitFrame("RESPONSE"))
                DiagnosticsLog.add("шифрование: гость получил ${response.kind}")
                check(response.kind != Handshake.Kind.FAIL) {
                    // Хост явно отверг ключ: повторять бессмысленно.
                    "хост отклонил ключ шифрования"
                }
                check(response.kind == Handshake.Kind.RESPONSE) { "ожидался RESPONSE, пришёл ${response.kind}" }
                check(
                    Handshake.verify(psk, Handshake.RESPONSE_LABEL, myPublic + response.publicKey, response.tag),
                ) { "неверный PSK или подмена ответа" }
                DiagnosticsLog.add("шифрование: тег RESPONSE верный")
                response.publicKey
            }

            Role.HOST -> {
                DiagnosticsLog.add("шифрование: хост ждёт INIT")
                val init = try {
                    Handshake.parse(awaitFrame("INIT"))
                } catch (malformed: IllegalArgumentException) {
                    // Несовместимый/битый кадр: сообщаем гостю, что повтор не поможет.
                    runCatching { raw.send(Handshake.fail()) }
                    throw malformed
                }
                DiagnosticsLog.add("шифрование: хост получил ${init.kind}")
                if (init.kind != Handshake.Kind.INIT ||
                    !Handshake.verify(psk, Handshake.INIT_LABEL, init.publicKey, init.tag)
                ) {
                    runCatching { raw.send(Handshake.fail()) }
                    throw IllegalStateException("неверный PSK или тип кадра рукопожатия")
                }
                DiagnosticsLog.add("шифрование: тег INIT верный")
                raw.send(Handshake.response(myPublic, psk, init.publicKey))
                init.publicKey
            }
        }

        val peerPublic = CryptoPrimitives.decodePublicPoint(
            bytes = peerPublicBytes,
            params = CryptoPrimitives.paramsOf(keyPair.private),
        )
        val sharedSecret = CryptoPrimitives.sharedSecret(keyPair.private, peerPublic)
        DiagnosticsLog.add("шифрование: ECDH выполнен (${sharedSecret.size} байт)")

        val keyMaterial = Hkdf.expand(
            pseudoRandomKey = Hkdf.extract(salt = psk, inputKeyMaterial = sharedSecret),
            info = INFO,
            length = 64,
        )

        val guestToHost = keyMaterial.copyOfRange(0, 32)
        val hostToGuest = keyMaterial.copyOfRange(32, 64)
        // Промежуточные секреты в куче не оставляем.
        keyMaterial.fill(0)
        sharedSecret.fill(0)

        val guestPublic: ByteArray
        val hostPublic: ByteArray
        if (role == Role.GUEST) {
            guestPublic = myPublic
            hostPublic = peerPublicBytes
        } else {
            guestPublic = peerPublicBytes
            hostPublic = myPublic
        }
        val digest = java.security.MessageDigest.getInstance("SHA-256")
        digest.update(BINDING_LABEL)
        digest.update(guestPublic)
        digest.update(hostPublic)
        binding = digest.digest()

        return if (role == Role.GUEST) {
            guestToHost to hostToGuest
        } else {
            hostToGuest to guestToHost
        }
    }

    private fun seal(plaintext: ByteArray): ByteArray {
        require(plaintext.size <= MAX_PLAINTEXT) { "кадр слишком большой: ${plaintext.size}" }
        val frame = CryptoPrimitives.aesGcmEncrypt(
            key = sendKey,
            nonce = CryptoPrimitives.nonce(sendCounter),
            plaintext = plaintext,
        )
        sendCounter++
        return frame
    }

    private fun open(frame: ByteArray): ByteArray {
        val plaintext = CryptoPrimitives.aesGcmDecrypt(
            key = receiveKey,
            nonce = CryptoPrimitives.nonce(receiveCounter),
            ciphertext = frame,
        )
        receiveCounter++
        return plaintext
    }

    private suspend fun decryptLoop() {
        try {
            raw.incoming.collect { frame ->
                val started = TransferProbe.begin()
                val plaintext = runCatching { open(frame) }.getOrElse { error ->
                    // Fail-closed: один битый кадр означает, что дальше
                    // расшифровывать нечего (счётчик nonce ушёл вперёд).
                    failClosed(error)
                    if (error is Error || error is CancellationException) throw error
                    throw CorruptFrame()
                }

                TransferProbe.end(TransferProbe.Phase.OPEN, frame.size, started)
                frames.send(plaintext)
            }
        } catch (_: CorruptFrame) {
            // Уже закрыты в failClosed(); дальше кадры не читаем.
        } finally {
            // Закрываем очередь всегда: иначе MessageSession не узнает об обрыве.
            _state.compareAndSet(SecureChannelState.Ready, SecureChannelState.Closed)
            frames.close()
        }
    }

    /**
     * Аварийное закрытие канала после ошибки расшифровки.
     *
     * Закрываем и очередь, и сырой канал: без этого MessageSession продолжал
     * бы ждать кадры, UI оставался в «Connected» до liveness-таймаута, а
     * слот сессии висел бы зря.
     */
    private suspend fun failClosed(error: Throwable, reason: String = "битый кадр") {
        _state.compareAndSet(SecureChannelState.Ready, SecureChannelState.Failed)
        DiagnosticsLog.addFailure("шифрование: $reason (${role.name}) — канал закрыт", error)
        frames.close()
        (raw as? Link)?.let { link -> runCatching { link.close() } }
    }

    /** Выбрасывается из decryptLoop после fail-closed, чтобы не читать дальше. */
    private class CorruptFrame : Exception("битый кадр")

    private companion object {
        val INFO: ByteArray = "trainchat/v1/session".toByteArray()
        val BINDING_LABEL: ByteArray = "trainchat/v1/binding".toByteArray()

        /** Лимит полезной нагрузки: 65535 байт кадра минус 16 байт GCM-тега. */
        const val MAX_PLAINTEXT: Int = 0xFFFF - 16
    }
}
