package dev.trainchat.chat

import dev.trainchat.proto.ChatAck
import dev.trainchat.proto.ChatDelete
import dev.trainchat.proto.ChatEdit
import dev.trainchat.proto.ChatImageChunk
import dev.trainchat.proto.ChatMessageWire
import dev.trainchat.proto.CloseReason
import dev.trainchat.proto.DeviceInfo
import dev.trainchat.proto.MediaInfo
import dev.trainchat.proto.Message
import dev.trainchat.proto.MessageSession
import dev.trainchat.proto.Participant
import dev.trainchat.proto.PlaybackAnchorMessage
import dev.trainchat.proto.PlaybackCommand
import dev.trainchat.proto.Reaction
import dev.trainchat.proto.RoomParticipants
import dev.trainchat.proto.SystemEvent
import dev.trainchat.proto.SystemEventKind
import dev.trainchat.proto.Typing
import dev.trainchat.proto.boundedForWire
import dev.trainchat.proto.mediaSyncAllowed
import dev.trainchat.util.bestEffort
import java.util.concurrent.ConcurrentHashMap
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
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * Транспорт комнаты. На хосте держит несколько сессий и ретранслирует
 * чат/события между гостями; на госте — одну сессию до хоста.
 */
class SwitchableTransport(
    private val scope: CoroutineScope,
    private val localMedia: (() -> MediaInfo?)? = null,
) : RoomTransport {

    data class DeliveryIssue(
        val messageType: String,
        val failedPeerIds: Set<String>,
        val atMillis: Long = System.currentTimeMillis(),
    )

    private val _incoming = MutableSharedFlow<RoomIncomingEvent>(extraBufferCapacity = 256)
    override val incomingEvents: Flow<RoomIncomingEvent> = _incoming.asSharedFlow()
    override val incoming: Flow<Message> = incomingEvents.map { it.message }

    private val _anchorRequests = MutableSharedFlow<Unit>(extraBufferCapacity = 16)

    /** Emits when an authenticated peer advertises readiness and asks for a fresh anchor. */
    val anchorRequests: Flow<Unit> = _anchorRequests.asSharedFlow()

    private val _participants = MutableStateFlow<List<Participant>>(emptyList())
    val participants: StateFlow<List<Participant>> = _participants.asStateFlow()

    private val _deliveryIssue = MutableStateFlow<DeliveryIssue?>(null)
    val deliveryIssue: StateFlow<DeliveryIssue?> = _deliveryIssue.asStateFlow()

    data class DeliveryResult(
        val messageType: String,
        val deliveredPeerIds: Set<String>,
        val failedPeerIds: Set<String>,
    )

    private val _deliveryResult = MutableStateFlow<DeliveryResult?>(null)
    val deliveryResult: StateFlow<DeliveryResult?> = _deliveryResult.asStateFlow()

    private val roster = ParticipantRoster()
    private val router = RoomRouter()
    private val verifier = SignedMessageVerifier()
    private val jobs = ConcurrentHashMap<MessageSession, Job>()
    private val inboundMutex = Mutex()
    private val deliveryMutex = Mutex()

    @Volatile
    private var hostMode = false

    @Volatile
    private var localId: String = ""

    @Volatile
    private var localName: String = ""

    @Volatile
    private var localReady: Boolean = false

    /** Атомарная привязка кадров к комнате: (UI roomId, полный signing room). */
    private data class RoomBinding(val roomId: String, val signingRoomId: String)

    @Volatile
    private var binding = RoomBinding("", "")

    /** Комната для маршрутизации событий; выставляет ChatRepository. */
    private val roomId: String
        get() = binding.roomId

    /** Полная 256-битная привязка для проверки подписей (fallback — [roomId]). */
    private val signingRoomId: String
        get() = binding.signingRoomId

    /**
     * Доподписывает исходящее локальное сообщение под домен конкретного пира
     * (compat 2.4.0/2.4.1). Возвращает null, если сообщение не наше/не подписывается.
     */
    @Volatile
    private var resigner: (suspend (Message, String) -> Message?)? = null

    fun configureResigner(resigner: suspend (Message, String) -> Message?) {
        this.resigner = resigner
    }

    /**
     * Проверка подписи — ECDSA + SHA-256. В проде scope живёт на Main,
     * поэтому выносим разбор кадров в Default; в тестах — на планировщик
     * scope, иначе `runCurrent()` не видит результат.
     */
    private val workDispatcher: CoroutineDispatcher =
        (scope.coroutineContext[ContinuationInterceptor] as? CoroutineDispatcher)
            ?.takeUnless { it is MainCoroutineDispatcher }
            ?: Dispatchers.Default

    override fun setRoomId(roomId: String) {
        // Новая комната не наследует signing-домен старой: окно между двумя
        // сеттерами не должно принимать кадры старой комнаты как новые.
        binding = RoomBinding(roomId, "")
    }

    fun setSigningRoomId(roomId: String) {
        binding = binding.copy(signingRoomId = roomId)
    }

    fun setRoomBinding(roomId: String, signingRoomId: String) {
        binding = RoomBinding(roomId, signingRoomId)
    }

    private fun sessionSigningRoom(session: MessageSession?, fallback: String): String {
        val negotiated = session?.negotiatedSigningRoomId
        return negotiated?.takeIf { it.isNotBlank() } ?: fallback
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
     * @return false при конфликте id или несовместимых доменах подписи гостей.
     */
    fun attachHostPeer(newSession: MessageSession, announce: Boolean = true): Boolean = tryAttachHostPeer(newSession, announce) == null

    @Synchronized
    internal fun tryAttachHostPeer(newSession: MessageSession, announce: Boolean): CloseReason? {
        val raw = newSession.peer.value ?: return CloseReason.IdentityConflict
        val claimed = raw.id.trim()
        if (claimed.isEmpty() || claimed == localId) return CloseReason.IdentityConflict
        // A relay cannot re-sign another guest's frames. Check before evicting
        // a previous session so a rejected upgrade leaves the roster intact.
        val peers = roster.snapshot()
        if (peers.any { it.info.id != claimed && it.session.peerUsesLegacySigningDomain != newSession.peerUsesLegacySigningDomain }) {
            return CloseReason.JoinRejected
        }
        val conflicts = peers.filter { it.info.id == claimed }
        if (conflicts.isNotEmpty()) {
            val sameInstall = raw.signingKey.isNotBlank() &&
                conflicts.all { it.info.signingKey == raw.signingKey }
            if (!sameInstall) return CloseReason.IdentityConflict
            // Полуоткрытая старая сессия того же устройства: новая её заменяет.
            conflicts.forEach {
                remove(it.session)
                scope.launch { it.session.close() }
            }
        }
        hostMode = true
        // ConnectionManager передаёт announce = false и публикует roster
        // после отправки Welcome: иначе RoomParticipants мог обогнать Welcome
        // и гость отбрасывал состав. Прямые вызовы (тесты/утилиты) сохраняют
        // прежнее поведение по умолчанию.
        addPeer(newSession, assignedId = claimed, announce = announce)
        return null
    }

    @Synchronized
    fun remove(session: MessageSession): Boolean {
        val toRemove = roster.remove(session)
        jobs.remove(session)?.cancel()
        // Нет такой сессии — нечего публиковать: иначе поздний finally
        // старой попытки дёргает `publishParticipants()` в новой комнате.
        if (toRemove.isEmpty()) return false
        if (hostMode) publishParticipants()
        return true
    }

    @Synchronized
    fun detach() {
        jobs.values.forEach { it.cancel() }
        jobs.clear()
        roster.clear()
        hostMode = false
        localReady = false
        verifier.clearSession()
        _participants.value = emptyList()
    }

    /**
     * Гость: отцепить ровно эту сессию. Позднее закрытие старой попытки
     * не должно снимать уже подключённую новую.
     */
    @Synchronized
    fun detach(session: MessageSession) {
        jobs.remove(session)?.cancel()
        val attached = roster.remove(session)
        if (attached.isEmpty()) return
        if (roster.snapshot().isEmpty()) {
            hostMode = false
            localReady = false
            verifier.clearSession()
            _participants.value = emptyList()
        } else if (hostMode) {
            publishParticipants()
        }
    }

    /** Закрыть все живые сессии перед закрытием комнаты. */
    @Synchronized
    fun closeAll() {
        val snapshot = roster.clear()
        jobs.values.forEach { it.cancel() }
        jobs.clear()
        _deliveryIssue.value = null
        _deliveryResult.value = null
        _participants.value = emptyList()
        scope.launch {
            snapshot.forEach { bestEffort { it.session.close() } }
        }
    }

    @androidx.annotation.VisibleForTesting
    internal fun activePeerJobCountForTest(): Int = jobs.size

    fun broadcastSystem(kind: SystemEventKind, actorName: String?) {
        val event = SystemEvent(
            kind = kind,
            actorName = actorName,
            atMillis = System.currentTimeMillis(),
        )
        scope.launch {
            emitIncoming(event)
            bestEffort { sendToPeers(event, router.broadcast(roster.snapshot())) }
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
        val snapshot = roster.snapshot()
        if (snapshot.isEmpty()) error("Нет подключения к комнате")
        val targets = if (hostMode && message is PlaybackAnchorMessage && localMedia != null) {
            val local = localMedia.invoke()
            snapshot.filter { mediaSyncAllowed(local, it.info.media) }
        } else {
            snapshot
        }
        if (targets.isNotEmpty()) sendToPeers(message, targets)
    }

    private fun addPeer(session: MessageSession, assignedId: String? = null, announce: Boolean = true) {
        val raw = session.peer.value
            ?: dev.trainchat.proto.DeviceInfo(role = dev.trainchat.proto.Role.GUEST, name = "")
        val info = raw.copy(
            name = raw.name.take(dev.trainchat.proto.MAX_DEVICE_NAME_CHARS),
            id = assignedId ?: raw.id,
        )
        val peer = TransportPeer(session = session, info = info)
        roster.add(peer)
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
                    for (message in inbox) inboundMutex.withLock { handle(peer, message) }
                }
            }
        }
        if (hostMode && announce) publishParticipants()
    }

    @Suppress("CyclomaticComplexMethod", "ReturnCount", "LongMethod", "ComplexCondition")
    private suspend fun handle(peer: TransportPeer, message: Message) {
        // A room switch can happen while a frame waits in the inbound channel.
        // Keep the room used for signature verification on the emitted event so
        // ChatInbox can discard it after a later room switch.
        val bound = binding
        val verifiedRoom = bound.roomId
        val verifiedSigningRoom = bound.signingRoomId.ifBlank { verifiedRoom }
        if (!hostMode) {
            if (message is RoomParticipants) {
                _participants.value = message.participants
                return
            }
            val hostPeer = roster.snapshot().firstOrNull()
            val hostDomain = sessionSigningRoom(hostPeer?.session, verifiedSigningRoom)
            val legacyDomain = hostPeer?.session?.legacySigningRoomId
                ?.takeIf { it.isNotBlank() && it != hostDomain }
            val accepted = if (hostPeer != null &&
                message is dev.trainchat.proto.MediaUpdate &&
                message.signature.isNullOrBlank() &&
                hostPeer.session.peerUsesLegacySigningDomain
            ) {
                // 2.4.0/2.4.1 не подписывали MediaUpdate: в compat-режиме
                // принимаем advisory-кадр старого хоста с атрибуцией из сессии.
                message.copy(
                    senderId = hostPeer.info.id,
                    senderKey = hostPeer.info.signingKey.takeIf { it.isNotBlank() },
                )
            } else {
                verifier.verifyFromHost(
                    message = message,
                    roomId = hostDomain,
                    host = hostPeer?.info,
                    fallbackRoomId = legacyDomain,
                ) ?: return
            }
            if (accepted is dev.trainchat.proto.MediaUpdate) {
                // Подпись хоста проверена: только теперь обновляем медиа сессии.
                hostPeer?.session?.updatePeerMedia(accepted.media)
            }
            emitIncoming(accepted, verifiedRoom)
            return
        }
        val peerDomain = sessionSigningRoom(peer.session, verifiedSigningRoom)

        when (message) {
            is ChatMessageWire -> {
                val accepted = verifier.verifyFromPeer(peer, message, peerDomain)
                if (!accepted) return
                // Идентичность всегда берём из аутентифицированной сессии:
                // подставленный гостем senderId иначе выдал бы его за другого.
                val enriched = message.copy(
                    senderId = peer.info.id,
                    senderName = peer.info.name,
                    senderKey = peer.info.signingKey.takeIf { it.isNotBlank() },
                )
                emitIncoming(enriched, verifiedRoom)
                relay(peer, enriched)
            }

            is ChatEdit -> {
                val accepted = verifier.verifyFromPeer(peer, message, peerDomain)
                if (!accepted) return
                val enriched = message.copy(
                    senderId = peer.info.id,
                    senderKey = peer.info.signingKey.takeIf { it.isNotBlank() },
                )
                emitIncoming(enriched, verifiedRoom)
                relay(peer, enriched)
            }

            is ChatDelete -> {
                val accepted = verifier.verifyFromPeer(peer, message, peerDomain)
                if (!accepted) return
                val enriched = message.copy(
                    senderId = peer.info.id,
                    senderKey = peer.info.signingKey.takeIf { it.isNotBlank() },
                )
                emitIncoming(enriched, verifiedRoom)
                relay(peer, enriched)
            }

            is Typing -> {
                val enriched = message.copy(senderId = peer.info.id, senderName = peer.info.name)
                emitIncoming(enriched, verifiedRoom)
                relay(peer, enriched)
            }

            is Reaction -> {
                val accepted = verifier.verifyFromPeer(peer, message, peerDomain)
                if (!accepted) return
                val enriched = message.copy(
                    senderId = peer.info.id,
                    senderName = peer.info.name,
                    senderKey = peer.info.signingKey.takeIf { it.isNotBlank() },
                )
                emitIncoming(enriched, verifiedRoom)
                relay(peer, enriched)
            }

            is ChatAck -> {
                val accepted = verifier.verifyFromPeer(peer, message, peerDomain)
                if (!accepted) return
                val enriched = message.copy(
                    senderId = peer.info.id,
                    senderKey = peer.info.signingKey.takeIf { it.isNotBlank() },
                )
                emitIncoming(enriched, verifiedRoom)
                relay(peer, enriched)
            }

            is ChatImageChunk -> {
                // Заголовок фото уже ушёл всем; без ретрансляции чанков
                // второй гость получал карточку без картинки. Автора берём
                // из сессии, чтобы чанк нельзя было подмешать в чужое фото.
                val accepted = verifier.verifyFromPeer(peer, message, peerDomain)
                if (!accepted) return
                val enriched = message.copy(
                    senderId = peer.info.id,
                    senderKey = peer.info.signingKey.takeIf { it.isNotBlank() },
                )
                emitIncoming(enriched, verifiedRoom)
                relay(peer, enriched)
            }

            is RoomParticipants -> Unit

            // Системные события приходят только от хоста. Гость не может
            // записать в историю хоста «X присоединился» с произвольным именем.
            is SystemEvent -> Unit

            is dev.trainchat.proto.MediaUpdate -> {
                // Медиа гостя обновляет только его карточку у хоста и не
                // ретранслируется другим как «медиа хоста». Требуем подпись:
                // неподписанное обновление могло подменить медиа-идентичность.
                // Исключение — compat-пир 2.4.0/2.4.1: он подписей не слал.
                val legacyUnsigned = message.signature.isNullOrBlank() &&
                    peer.session.peerUsesLegacySigningDomain
                val accepted = legacyUnsigned || verifier.verifyFromPeer(peer, message, peerDomain)
                if (!accepted) return
                val enriched = message.copy(
                    senderId = peer.info.id,
                    senderKey = peer.info.signingKey.takeIf { it.isNotBlank() },
                )
                val boundedMedia = enriched.media?.boundedForWire()
                roster.update(peer.session) { it.copy(info = it.info.copy(media = boundedMedia)) }
                peer.session.updatePeerMedia(boundedMedia)
                if (enriched.requestAnchor) _anchorRequests.tryEmit(Unit)
            }

            is dev.trainchat.proto.ReadyState -> {
                // Атрибуция по аутентифицированной сессии: гость меняет
                // только собственную запись ready.
                roster.update(peer.session) { it.copy(ready = message.ready) }
                publishParticipants()
            }

            is PlaybackCommand -> {
                val accepted = verifier.verifyFromPeer(peer, message, peerDomain)
                if (!accepted) return
                val enriched = message.copy(
                    senderId = peer.info.id,
                    senderKey = peer.info.signingKey.takeIf { it.isNotBlank() },
                )
                emitIncoming(enriched, verifiedRoom)
            }

            // Якоря публикует только хост; входящий от гостя игнорируем.
            is PlaybackAnchorMessage -> Unit

            // Неизвестные сообщения от гостя не пропускаем в общий поток.
            else -> Unit
        }
    }

    private suspend fun emitIncoming(message: Message, forRoom: String = roomId) {
        _incoming.emit(RoomIncomingEvent(forRoom.takeIf { it.isNotBlank() }, message))
    }

    /** Authenticated peer media is needed to gate host commands per sender. */
    fun mediaForPeer(peerId: String): MediaInfo? = roster.snapshot().firstOrNull { it.info.id == peerId }?.info?.media

    /** Живой DeviceInfo действующей сессии пира (медиа/ключ из сессии, не из ростера). */
    fun peerInfo(peerId: String): DeviceInfo? = roster.snapshot().firstOrNull { it.info.id == peerId }
        ?.let { it.session.peer.value ?: it.info }

    private suspend fun relay(origin: TransportPeer, message: Message) {
        sendToPeers(message, router.relay(roster.snapshot(), origin))
    }

    /** Сохраняет одинаковый порядок рассылки у всех участников комнаты. */
    @Suppress("TooGenericExceptionCaught") // One broken peer must not stop delivery to the rest of the room.
    private suspend fun sendToPeers(message: Message, snapshot: List<TransportPeer>) = deliveryMutex.withLock {
        val deliveredPeerIds = linkedSetOf<String>()
        var lastError: Throwable? = null
        val failedPeerIds = linkedSetOf<String>()
        val fallbackDomain = signingRoomId.ifBlank { roomId }
        snapshot.forEach { peer ->
            try {
                // Хост с разнородными по версии гостями подписывает кадр под
                // домен каждого пира (compat-режим фиксируется на сессию).
                val peerDomain = sessionSigningRoom(peer.session, fallbackDomain)
                val outgoing = resigner?.invoke(message, peerDomain) ?: message
                peer.session.send(outgoing)
                deliveredPeerIds += peer.info.id
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                lastError = error
                failedPeerIds += peer.info.id
            }
        }
        _deliveryIssue.value = failedPeerIds.takeIf { it.isNotEmpty() }?.let {
            DeliveryIssue(message::class.simpleName ?: "Message", it)
        }
        _deliveryResult.value = DeliveryResult(
            messageType = message::class.simpleName ?: "Message",
            deliveredPeerIds = deliveredPeerIds,
            failedPeerIds = failedPeerIds,
        )
        if (deliveredPeerIds.isEmpty() && snapshot.isNotEmpty()) {
            throw lastError ?: IllegalStateException("Сообщение не доставлено")
        }
    }

    /** Разослать актуальный состав всем подключённым гостям (вызывает хост). */
    @Synchronized
    fun publishParticipants() {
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
            roster.snapshot().forEach {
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
        val snapshot = router.broadcast(roster.snapshot())
        scope.launch {
            bestEffort { sendToPeers(RoomParticipants(list), snapshot) }
        }
    }
}
