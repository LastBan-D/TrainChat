package dev.trainchat.chat

import dev.trainchat.crypto.MessageSigner
import dev.trainchat.proto.ChatAck
import dev.trainchat.proto.ChatDelete
import dev.trainchat.proto.ChatEdit
import dev.trainchat.proto.ChatImageChunk
import dev.trainchat.proto.ChatMessageWire
import dev.trainchat.proto.Message
import dev.trainchat.proto.MessageSession
import dev.trainchat.proto.Participant
import dev.trainchat.proto.PlaybackAnchorMessage
import dev.trainchat.proto.PlaybackCommand
import dev.trainchat.proto.Reaction
import dev.trainchat.proto.RoomParticipants
import dev.trainchat.proto.SystemEvent
import dev.trainchat.proto.Typing
import dev.trainchat.util.bestEffort
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.coroutines.ContinuationInterceptor
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.MainCoroutineDispatcher
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Транспорт комнаты. На хосте держит несколько сессий и ретранслирует
 * чат/события между гостями; на госте — одну сессию до хоста.
 */
class SwitchableTransport(private val scope: CoroutineScope) : ChatTransport {

    private data class Peer(
        val session: MessageSession,
        var info: dev.trainchat.proto.DeviceInfo,
        var ready: Boolean = false,
    )

    private val _incoming = MutableSharedFlow<Message>(extraBufferCapacity = 256)
    override val incoming: Flow<Message> = _incoming.asSharedFlow()

    private val _participants = MutableStateFlow<List<Participant>>(emptyList())
    val participants: StateFlow<List<Participant>> = _participants.asStateFlow()

    private val peers = CopyOnWriteArrayList<Peer>()
    private val jobs = ConcurrentHashMap<MessageSession, Job>()

    @Volatile
    private var hostMode = false

    @Volatile
    private var localId: String = ""

    @Volatile
    private var localName: String = ""

    @Volatile
    private var localReady: Boolean = false

    /** Комната, к которой привязаны подписи; выставляет ChatRepository. */
    @Volatile
    private var roomId: String = ""

    /**
     * Проверка подписи — ECDSA + SHA-256. В проде scope живёт на Main,
     * поэтому выносим разбор кадров в Default; в тестах — на планировщик
     * scope, иначе `runCurrent()` не видит результат.
     */
    private val workDispatcher: CoroutineDispatcher =
        (scope.coroutineContext[ContinuationInterceptor] as? CoroutineDispatcher)
            ?.takeUnless { it is MainCoroutineDispatcher }
            ?: Dispatchers.Default

    /** Гость: первый увиденный ключ закрепляется за senderId (TOFU). */
    private val pinnedKeys = ConcurrentHashMap<String, String>()

    override fun setRoomId(id: String) {
        roomId = id
    }

    fun configureLocal(id: String, name: String) {
        localId = id
        localName = name
    }

    /** Гость: единственная сессия до хоста. */
    @Synchronized
    fun attach(newSession: MessageSession) {
        detach()
        hostMode = false
        addPeer(newSession)
    }

    /**
     * Хост: добавить ещё одного гостя.
     *
     * id гостя больше не переписывается: подпись покрывает `senderId`, и
     * подмена id сделала бы подписанные сообщения неотличимыми от чужих.
     *
     * @return false — id занят другой установкой; тот же ключ означает
     *   переподключение той же установки, и устаревшая сессия снимается.
     */
    @Synchronized
    fun attachHostPeer(newSession: MessageSession): Boolean {
        val raw = newSession.peer.value ?: return false
        val claimed = raw.id.trim()
        if (claimed.isEmpty() || claimed == localId) return false
        val conflicts = peers.filter { it.info.id == claimed }
        if (conflicts.isNotEmpty()) {
            val sameInstall = raw.signingKey.isNotBlank() &&
                conflicts.all { it.info.signingKey == raw.signingKey }
            if (!sameInstall) return false
            // Полуоткрытая старая сессия того же устройства: новая её заменяет.
            conflicts.forEach { remove(it.session) }
        }
        hostMode = true
        addPeer(newSession, assignedId = claimed)
        return true
    }

    @Synchronized
    fun remove(session: MessageSession) {
        val toRemove = peers.filter { it.session === session }
        jobs.remove(session)?.cancel()
        // Нет такой сессии — нечего публиковать: иначе поздний finally
        // старой попытки дёргает `publishParticipants()` в новой комнате.
        if (toRemove.isEmpty()) return
        peers.removeAll(toRemove.toSet())
        if (hostMode) publishParticipants()
    }

    @Synchronized
    fun detach() {
        jobs.values.forEach { it.cancel() }
        jobs.clear()
        peers.clear()
        hostMode = false
        localReady = false
        pinnedKeys.clear()
        _participants.value = emptyList()
    }

    /**
     * Гость: отцепить ровно эту сессию. Позднее закрытие старой попытки
     * не должно снимать уже подключённую новую.
     */
    @Synchronized
    fun detach(session: MessageSession) {
        jobs.remove(session)?.cancel()
        val attached = peers.filter { it.session === session }
        if (attached.isEmpty()) return
        peers.removeAll(attached.toSet())
        if (peers.isEmpty()) {
            hostMode = false
            localReady = false
            pinnedKeys.clear()
            _participants.value = emptyList()
        } else if (hostMode) {
            publishParticipants()
        }
    }

    /** Закрыть все живые сессии перед закрытием комнаты. */
    @Synchronized
    fun closeAll() {
        val snapshot = ArrayList(peers)
        peers.clear()
        _participants.value = emptyList()
        scope.launch {
            snapshot.forEach { bestEffort { it.session.close() } }
        }
    }

    fun broadcastSystem(kind: String, actorName: String?) {
        val event = SystemEvent(
            kind = kind,
            actorName = actorName,
            atMillis = System.currentTimeMillis(),
        )
        scope.launch {
            _incoming.emit(event)
            peers.forEach { peer ->
                bestEffort { peer.session.send(event) }
            }
        }
    }

    fun setLocalReady(ready: Boolean) {
        localReady = ready
        if (hostMode) {
            publishParticipants()
        } else {
            _participants.value = _participants.value.map {
                if (it.id == localId) it.copy(ready = ready) else it
            }
            scope.launch { bestEffort { send(dev.trainchat.proto.ReadyState(ready)) } }
        }
    }

    override suspend fun send(message: Message) {
        // Kotlin toList() читает size и первый элемент раздельно при одном peer.
        val snapshot = ArrayList(peers)
        if (snapshot.isEmpty()) error("Нет подключения к комнате")
        // Нельзя глотать все ошибки: чат считал бы сообщение отправленным,
        // хотя ни одна сессия его не приняла, и retry был бы невозможен.
        var delivered = 0
        var lastError: Throwable? = null
        snapshot.forEach { peer ->
            try {
                peer.session.send(message)
                delivered++
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Throwable) {
                lastError = error
            }
        }
        if (delivered == 0) {
            throw lastError ?: IllegalStateException("Сообщение не доставлено")
        }
    }

    private fun addPeer(session: MessageSession, assignedId: String? = null) {
        val raw = session.peer.value
            ?: dev.trainchat.proto.DeviceInfo(role = dev.trainchat.proto.Role.GUEST, name = "Гость")
        val info = raw.copy(
            name = raw.name.take(dev.trainchat.proto.MAX_DEVICE_NAME_CHARS),
            id = assignedId ?: raw.id,
        )
        val peer = Peer(session = session, info = info)
        peers.add(peer)
        // Проверка подписи — ECDSA + SHA-256: на Main она складывалась бы
        // с потоком кадров фото и вешала интерфейс.
        jobs[session] = scope.launch(start = CoroutineStart.UNDISPATCHED) {
            coroutineScope {
                val inbox = Channel<Message>(Channel.BUFFERED)
                // К моменту возврата из attach оба потока уже подписаны.
                launch(start = CoroutineStart.UNDISPATCHED) {
                    session.messages.collect { inbox.send(it) }
                }
                launch(start = CoroutineStart.UNDISPATCHED) {
                    session.roster.collect { inbox.send(it) }
                }
                withContext(workDispatcher) {
                    for (message in inbox) handle(peer, message)
                }
            }
        }
        if (hostMode) publishParticipants()
    }

    private suspend fun handle(peer: Peer, message: Message) {
        if (!hostMode) {
            if (message is RoomParticipants) {
                _participants.value = message.participants
                return
            }
            val accepted = verifyFromHost(message) ?: return
            _incoming.emit(accepted)
            return
        }

        when (message) {
            is ChatMessageWire -> {
                val accepted = signedFromPeerAccepted(
                    senderId = message.senderId,
                    senderKey = message.senderKey,
                    signature = message.signature,
                    expectedId = peer.info.id,
                    expectedKey = peer.info.signingKey,
                    payload = canonicalPayload(roomId, message),
                )
                if (!accepted) return
                // Идентичность всегда берём из аутентифицированной сессии:
                // подставленный гостем senderId иначе выдал бы его за другого.
                val enriched = message.copy(
                    senderId = peer.info.id,
                    senderName = peer.info.name,
                    senderKey = peer.info.signingKey.takeIf { it.isNotBlank() },
                )
                _incoming.emit(enriched)
                relay(peer, enriched)
            }

            is ChatEdit -> {
                val accepted = signedFromPeerAccepted(
                    senderId = message.senderId,
                    senderKey = message.senderKey,
                    signature = message.signature,
                    expectedId = peer.info.id,
                    expectedKey = peer.info.signingKey,
                    payload = canonicalPayload(roomId, message),
                )
                if (!accepted) return
                val enriched = message.copy(
                    senderId = peer.info.id,
                    senderKey = peer.info.signingKey.takeIf { it.isNotBlank() },
                )
                _incoming.emit(enriched)
                relay(peer, enriched)
            }

            is ChatDelete -> {
                val accepted = signedFromPeerAccepted(
                    senderId = message.senderId,
                    senderKey = message.senderKey,
                    signature = message.signature,
                    expectedId = peer.info.id,
                    expectedKey = peer.info.signingKey,
                    payload = canonicalPayload(roomId, message),
                )
                if (!accepted) return
                val enriched = message.copy(
                    senderId = peer.info.id,
                    senderKey = peer.info.signingKey.takeIf { it.isNotBlank() },
                )
                _incoming.emit(enriched)
                relay(peer, enriched)
            }

            is Typing -> {
                val enriched = message.copy(senderId = peer.info.id, senderName = peer.info.name)
                _incoming.emit(enriched)
                relay(peer, enriched)
            }

            is Reaction -> {
                val accepted = signedFromPeerAccepted(
                    senderId = message.senderId,
                    senderKey = message.senderKey,
                    signature = message.signature,
                    expectedId = peer.info.id,
                    expectedKey = peer.info.signingKey,
                    payload = canonicalPayload(roomId, message),
                )
                if (!accepted) return
                val enriched = message.copy(
                    senderId = peer.info.id,
                    senderName = peer.info.name,
                    senderKey = peer.info.signingKey.takeIf { it.isNotBlank() },
                )
                _incoming.emit(enriched)
                relay(peer, enriched)
            }

            is ChatAck -> {
                val accepted = signedFromPeerAccepted(
                    senderId = message.senderId,
                    senderKey = message.senderKey,
                    signature = message.signature,
                    expectedId = peer.info.id,
                    expectedKey = peer.info.signingKey,
                    payload = canonicalPayload(roomId, message),
                )
                if (!accepted) return
                val enriched = message.copy(
                    senderId = peer.info.id,
                    senderKey = peer.info.signingKey.takeIf { it.isNotBlank() },
                )
                _incoming.emit(enriched)
                relay(peer, enriched)
            }

            is ChatImageChunk -> {
                // Заголовок фото уже ушёл всем; без ретрансляции чанков
                // второй гость получал карточку без картинки. Автора берём
                // из сессии, чтобы чанк нельзя было подмешать в чужое фото.
                val accepted = signedFromPeerAccepted(
                    senderId = message.senderId,
                    senderKey = message.senderKey,
                    signature = message.signature,
                    expectedId = peer.info.id,
                    expectedKey = peer.info.signingKey,
                    payload = canonicalPayload(roomId, message),
                )
                if (!accepted) return
                val enriched = message.copy(
                    senderId = peer.info.id,
                    senderKey = peer.info.signingKey.takeIf { it.isNotBlank() },
                )
                _incoming.emit(enriched)
                relay(peer, enriched)
            }

            is RoomParticipants -> Unit

            // Системные события приходят только от хоста. Гость не может
            // записать в историю хоста «X присоединился» с произвольным именем.
            is SystemEvent -> Unit

            is dev.trainchat.proto.MediaUpdate -> {
                // Медиа гостя обновляет только его карточку у хоста и не
                // ретранслируется другим как «медиа хоста».
                peer.info = peer.info.copy(media = message.media)
            }

            is dev.trainchat.proto.ReadyState -> {
                // Атрибуция по аутентифицированной сессии: гость меняет
                // только собственную запись ready.
                peer.ready = message.ready
                publishParticipants()
            }

            is PlaybackCommand -> {
                val accepted = signedFromPeerAccepted(
                    senderId = message.senderId,
                    senderKey = message.senderKey,
                    signature = message.signature,
                    expectedId = peer.info.id,
                    expectedKey = peer.info.signingKey,
                    payload = canonicalPayload(roomId, message),
                )
                if (!accepted) return
                val enriched = message.copy(
                    senderId = peer.info.id,
                    senderKey = peer.info.signingKey.takeIf { it.isNotBlank() },
                )
                _incoming.emit(enriched)
            }

            // Якоря публикует только хост; входящий от гостя игнорируем.
            is PlaybackAnchorMessage -> Unit

            // Неизвестные сообщения от гостя не пропускаем в общий поток.
            else -> Unit
        }
    }

    /**
     * Подписанное сообщение от гостя: подпись должна сходиться с ключом,
     * выданным при подтверждении, а id — совпадать с id сессии.
     */
    private fun signedFromPeerAccepted(
        senderId: String?,
        senderKey: String?,
        signature: String?,
        expectedId: String,
        expectedKey: String,
        payload: ByteArray,
    ): Boolean {
        if (signature.isNullOrBlank()) return false
        if (expectedKey.isBlank()) return false
        if (senderId != expectedId) return false
        if (senderKey != expectedKey) return false
        return MessageSigner.verify(expectedKey, payload, signature)
    }

    /**
     * Гость проверяет подпись ключом, который приписал хост, и закрепляет
     * первый валидный ключ за senderId в пределах текущей сессии. При новом
     * attach (реконнект) закрепление начинается заново: гарантия ограничена
     * сессией, а стабильность id между реконнектами обеспечивает хост.
     */
    @Suppress("ReturnCount")
    private fun verifyFromHost(message: Message): Message? {
        val senderId: String?
        val senderKey: String?
        val signature: String?
        val payload: ByteArray
        when (message) {
            is ChatMessageWire -> {
                senderId = message.senderId
                senderKey = message.senderKey
                signature = message.signature
                payload = canonicalPayload(roomId, message)
            }

            is ChatEdit -> {
                senderId = message.senderId
                senderKey = message.senderKey
                signature = message.signature
                payload = canonicalPayload(roomId, message)
            }

            is ChatDelete -> {
                senderId = message.senderId
                senderKey = message.senderKey
                signature = message.signature
                payload = canonicalPayload(roomId, message)
            }

            is Reaction -> {
                senderId = message.senderId
                senderKey = message.senderKey
                signature = message.signature
                payload = canonicalPayload(roomId, message)
            }

            is ChatImageChunk -> {
                senderId = message.senderId
                senderKey = message.senderKey
                signature = message.signature
                payload = canonicalPayload(roomId, message)
            }

            is ChatAck -> {
                senderId = message.senderId
                senderKey = message.senderKey
                signature = message.signature
                payload = canonicalPayload(roomId, message)
            }

            // Команды воспроизведения идут только от гостя хосту.
            is PlaybackCommand -> return null

            else -> return message
        }
        if (signature.isNullOrBlank()) {
            // v4 всегда подписывает; неподписанное — отбрасываем.
            return null
        }
        val id = senderId.orEmpty()
        val key = senderKey.orEmpty()
        if (id.isBlank() || key.isBlank()) return null
        if (!MessageSigner.verify(key, payload, signature)) return null
        // Ключ хоста уже подтверждён Hello/QR — требуем именно его.
        val host = peers.firstOrNull()?.info
        if (host != null && id == host.id && key != host.signingKey) return null
        val pinned = pinnedKeys.putIfAbsent(id, key)
        if (pinned != null && pinned != key) return null
        return message
    }

    private fun relay(origin: Peer, message: Message) {
        peers.filter { it.session !== origin.session }.forEach { peer ->
            scope.launch { bestEffort { peer.session.send(message) } }
        }
    }

    private fun publishParticipants() {
        if (!hostMode) return
        val list = buildList {
            add(
                Participant(
                    id = localId,
                    name = localName,
                    isHost = true,
                    ready = localReady,
                ),
            )
            peers.forEach {
                add(
                    Participant(
                        id = it.info.id,
                        name = it.info.name,
                        isHost = false,
                        ready = it.ready,
                    ),
                )
            }
        }
        _participants.value = list
        scope.launch {
            peers.forEach { peer ->
                bestEffort { peer.session.send(RoomParticipants(list)) }
            }
        }
    }
}
