package dev.trainchat.chat

import dev.trainchat.proto.ChatAck
import dev.trainchat.proto.ChatDelete
import dev.trainchat.proto.ChatEdit
import dev.trainchat.proto.ChatImageChunk
import dev.trainchat.proto.ChatMessageWire
import dev.trainchat.proto.Message
import dev.trainchat.proto.MessageSession
import dev.trainchat.proto.Participant
import dev.trainchat.proto.Reaction
import dev.trainchat.proto.RoomParticipants
import dev.trainchat.proto.SystemEvent
import dev.trainchat.proto.Typing
import dev.trainchat.util.bestEffort
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList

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

    fun configureLocal(id: String, name: String) {
        localId = id
        localName = name
    }

    /** Гость: единственная сессия до хоста. */
    fun attach(newSession: MessageSession) {
        detach()
        hostMode = false
        addPeer(newSession)
    }

    /** Хост: добавить ещё одного гостя. */
    fun attachHostPeer(newSession: MessageSession) {
        hostMode = true
        addPeer(newSession)
    }

    /**
     * Хост не даёт двум сессиям один id: иначе правки/удаления одного гостя
     * применялись бы к сообщениям другого. Стабильность id между
     * переподключениями сохраняется, чтобы автор мог править свои прежние
     * сообщения.
     *
     * Это защита от коллизий, а не аутентификация: комнату открывают по PSK,
     * и участник, знающий ключ, теоретически может назваться id другого
     * гостя, пока тот отключён. Настоящая проверка личности устройства
     * (подпись сообщений ключом, выданным при подтверждении) — задача 2.4.
     */
    private fun hostAssignedId(raw: String?): String {
        val candidate = raw?.trim()?.takeIf { it.isNotEmpty() }
        val taken = peers.map { it.info.id }.toSet() + localId
        return if (candidate != null && candidate !in taken) candidate
        else "peer-${java.util.UUID.randomUUID()}"
    }

    fun remove(session: MessageSession) {
        val toRemove = peers.filter { it.session === session }
        jobs.remove(session)?.cancel()
        // Нет такой сессии — нечего публиковать: иначе поздний finally
        // старой попытки дёргает `publishParticipants()` в новой комнате.
        if (toRemove.isEmpty()) return
        peers.removeAll(toRemove.toSet())
        if (hostMode) publishParticipants()
    }

    fun detach() {
        jobs.values.forEach { it.cancel() }
        jobs.clear()
        peers.clear()
        hostMode = false
        localReady = false
        _participants.value = emptyList()
    }

    /**
     * Гость: отцепить ровно эту сессию. Позднее закрытие старой попытки
     * не должно снимать уже подключённую новую.
     */
    fun detach(session: MessageSession) {
        jobs.remove(session)?.cancel()
        val attached = peers.filter { it.session === session }
        if (attached.isEmpty()) return
        peers.removeAll(attached.toSet())
        if (peers.isEmpty()) {
            hostMode = false
            localReady = false
            _participants.value = emptyList()
        } else if (hostMode) {
            publishParticipants()
        }
    }

    /** Закрыть все живые сессии перед закрытием комнаты. */
    fun closeAll() {
        val snapshot = peers.toList()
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
        val snapshot = peers.toList()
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

    private fun addPeer(session: MessageSession) {
        val raw = session.peer.value
            ?: dev.trainchat.proto.DeviceInfo(role = dev.trainchat.proto.Role.GUEST, name = "Гость")
        val info = raw.copy(
            name = raw.name.take(dev.trainchat.proto.MAX_DEVICE_NAME_CHARS),
            id = if (hostMode) hostAssignedId(raw.id) else raw.id,
        )
        val peer = Peer(session = session, info = info)
        peers.add(peer)
        jobs[session] = scope.launch {
            session.messages.collect { message -> handle(peer, message) }
        }
        if (hostMode) publishParticipants()
    }

    private suspend fun handle(peer: Peer, message: Message) {
        if (!hostMode) {
            if (message is RoomParticipants) {
                _participants.value = message.participants
                return
            }
            _incoming.emit(message)
            return
        }

        when (message) {
            is ChatMessageWire -> {
                // Идентичность всегда берём из аутентифицированной сессии:
                // подставленный гостем senderId иначе выдал бы его за другого.
                val enriched = message.copy(
                    senderId = peer.info.id,
                    senderName = peer.info.name,
                )
                _incoming.emit(enriched)
                relay(peer, enriched)
            }

            is ChatEdit -> {
                val enriched = message.copy(senderId = peer.info.id)
                _incoming.emit(enriched)
                relay(peer, enriched)
            }

            is ChatDelete -> {
                val enriched = message.copy(senderId = peer.info.id)
                _incoming.emit(enriched)
                relay(peer, enriched)
            }

            is Typing -> {
                val enriched = message.copy(senderId = peer.info.id, senderName = peer.info.name)
                _incoming.emit(enriched)
                relay(peer, enriched)
            }

            is Reaction -> {
                val enriched = message.copy(senderId = peer.info.id, senderName = peer.info.name)
                _incoming.emit(enriched)
                relay(peer, enriched)
            }

            is ChatAck -> {
                _incoming.emit(message)
                relay(peer, message)
            }

            is ChatImageChunk -> {
                // Заголовок фото уже ушёл всем; без ретрансляции чанков
                // второй гость получал карточку без картинки. Автора берём
                // из сессии, чтобы чанк нельзя было подмешать в чужое фото.
                val enriched = message.copy(senderId = peer.info.id)
                _incoming.emit(enriched)
                relay(peer, enriched)
            }

            is RoomParticipants -> Unit

            // Системные события приходят только от хоста. Гость не может
            // записать в историю хоста «X присоединился» с произвольным именем.
            is SystemEvent -> Unit

            is dev.trainchat.proto.MediaUpdate -> {
                peer.info = peer.info.copy(media = message.media)
                relay(peer, message)
            }

            is dev.trainchat.proto.ReadyState -> {
                peer.ready = message.ready
                publishParticipants()
            }

            else -> _incoming.emit(message)
        }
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
