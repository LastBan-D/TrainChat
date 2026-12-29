package dev.trainchat.chat

import dev.trainchat.proto.ChatDelete
import dev.trainchat.proto.Message
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.asSharedFlow

internal class FakeTransport :
    RoomTransport,
    PeerTargetedRoomTransport {
    private val incomingFlow = MutableSharedFlow<Message>(extraBufferCapacity = 64)
    private val eventFlow = MutableSharedFlow<RoomIncomingEvent>(extraBufferCapacity = 64)

    override val incoming = incomingFlow.asSharedFlow()
    override val incomingEvents = eventFlow.asSharedFlow()

    val sent = mutableListOf<Message>()
    val targets = mutableListOf<String>()
    var sendGate: CompletableDeferred<Unit>? = null
    var failNextSend = false
    var cancelNextSend = false
    var deleteEntered: CompletableDeferred<Unit>? = null
    var deleteGate: CompletableDeferred<Unit>? = null

    suspend fun deliver(message: Message) {
        incomingFlow.emit(message)
        eventFlow.emit(RoomIncomingEvent(null, message))
    }

    suspend fun deliverForRoom(roomId: String, message: Message) {
        eventFlow.emit(RoomIncomingEvent(roomId, message))
    }

    override suspend fun send(message: Message) {
        val entered = deleteEntered
        val gate = deleteGate
        if (message is ChatDelete && entered != null && gate != null) {
            entered.complete(Unit)
            gate.await()
        }
        if (cancelNextSend) {
            cancelNextSend = false
            throw kotlinx.coroutines.CancellationException("таймаут быстрого ответа")
        }
        if (failNextSend) {
            failNextSend = false
            error("нет связи")
        }
        sent += message
    }

    override suspend fun sendToPeer(message: Message, recipientKey: String) {
        sendGate?.await()
        targets += recipientKey
        send(message)
    }
}

internal class RoomMemoryStore : dev.trainchat.chat.MessageStore {
    val rooms = mutableMapOf<String, List<ChatMessage>>()

    override fun load(roomId: String): List<ChatMessage> = rooms[roomId].orEmpty()

    override fun save(roomId: String, messages: List<ChatMessage>): Boolean {
        rooms[roomId] = messages
        return true
    }

    override fun clear(): Boolean {
        rooms.clear()
        return true
    }
}

internal class SingleFileStore : dev.trainchat.chat.MessageStore {
    @Volatile var roomId: String? = null

    @Volatile var messages: List<ChatMessage> = emptyList()

    @Volatile var emptySaves = 0

    @Volatile var loadCalls = 0

    override fun load(roomId: String): List<ChatMessage> = if (this.roomId == roomId) messages else emptyList()

    override fun loadOutcome(roomId: String): dev.trainchat.chat.HistoryLoad {
        loadCalls++
        return if (this.roomId == roomId) {
            dev.trainchat.chat.HistoryLoad.Loaded(messages)
        } else {
            dev.trainchat.chat.HistoryLoad.Empty
        }
    }

    override fun save(roomId: String, messages: List<ChatMessage>): Boolean {
        this.roomId = roomId
        this.messages = messages
        // счётчик — последним, чтобы poll по нему не прочитал старый список
        if (messages.isEmpty()) emptySaves++
        return true
    }

    override fun clear(): Boolean {
        roomId = null
        messages = emptyList()
        return true
    }
}
