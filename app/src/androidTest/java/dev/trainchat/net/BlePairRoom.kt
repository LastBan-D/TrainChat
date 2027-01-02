package dev.trainchat.net

import android.content.Context
import androidx.test.core.app.ActivityScenario
import dev.trainchat.MainActivity
import dev.trainchat.TrainChatApplication
import dev.trainchat.di.appGraph
import dev.trainchat.di.decodePairingCode
import dev.trainchat.diag.TransferProbe
import dev.trainchat.model.ChatMessage
import dev.trainchat.model.ConnectionStatus
import dev.trainchat.model.MessageStatus
import java.io.File
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout

internal class BlePairRoom(private val context: Context, private val stage: (String) -> Unit) {
    private val connection get() = appGraph.connection
    private val chat get() = appGraph.chat

    suspend fun run(host: Boolean, marker: String, extended: Boolean) = coroutineScope {
        stage("startup")
        val code = File(context.filesDir, "pair-code")
        ActivityScenario.launch(MainActivity::class.java).use {
            withContext(Dispatchers.Main) {
                check((context.applicationContext as TrainChatApplication).ensureStarted())
            }
            try {
                withTimeout(75000L) {
                    if (host) hostRoom(code) else joinRoom(code)
                    connection.status.first { it == ConnectionStatus.Connected }
                    checkNotNull(connection.peer.value)
                    stage("connected")
                    while (!appGraph.isChatSessionReady()) delay(100)
                }
                // AppNavHost consumes RoomClosed and resets it to Idle. Subscribe
                // before sending the final chat acknowledgment, not after it.
                val roomClosed = if (host) {
                    null
                } else {
                    async(Dispatchers.Main.immediate, start = CoroutineStart.UNDISPATCHED) {
                        connection.status.first { it == ConnectionStatus.RoomClosed }
                    }
                }
                withTimeout(55000L) { messages(host, marker) }
                stage("chat_ok")
                if (extended) {
                    TransferProbe.sink = { phase, bytes, nanos ->
                        stage("timing_${phase.name.lowercase()}_${bytes}_${nanos / 1_000L}")
                    }
                    val media = BlePairMedia(host, marker, stage)
                    withTimeout(90000L) {
                        media.edits()
                        media.photo(true, 64)
                        media.photo(false, 256)
                        media.photo(true, 320)
                    }
                    withTimeout(230000L) { media.movie(context) }
                    withTimeout(75000L) { reconnect(host, marker) }
                    withTimeout(75000L) { media.photo(true, 448, interrupt = true) }
                }
                withTimeout(15000L) {
                    if (host) {
                        withContext(Dispatchers.Main) { connection.closeRoom() }
                        connection.status.first { it == ConnectionStatus.Idle }
                    } else {
                        checkNotNull(roomClosed).await()
                    }
                }
                delay(1800)
                check(connection.status.value in setOf(ConnectionStatus.Idle, ConnectionStatus.RoomClosed))
                check(connection.peerJobCountForTest() == 0 && connection.preAuthSlotCountForTest() == 0)
                check(appGraph.transport.activePeerJobCountForTest() == 0)
                stage("closed")
            } finally {
                TransferProbe.sink = null
                code.delete()
                withContext(Dispatchers.Main) { connection.disconnect() }
            }
        }
    }

    private suspend fun reconnect(host: Boolean, marker: String) {
        stage("drop")
        if (host) {
            incoming("drop $marker")
            delay(500)
            withContext(Dispatchers.Main) { appGraph.transport.closeAll() }
            connection.status.first { it == ConnectionStatus.Hosting }
        } else {
            checkNotNull(chat.send("drop $marker"))
            connection.status.first { it == ConnectionStatus.Reconnecting }
        }
        stage("lost")
        connection.status.first { it == ConnectionStatus.Connected }
        while (!appGraph.isChatSessionReady()) delay(100)
        if (host) {
            checkNotNull(chat.send("again $marker"))
            incoming("restored $marker")
        } else {
            incoming("again $marker")
            checkNotNull(chat.send("restored $marker"))
        }
        val ids = chat.messages.value.filter { it.text.contains(marker) }.map { it.id }
        check(ids.isNotEmpty() && ids.distinct().size == ids.size)
        stage("restored")
    }

    private suspend fun hostRoom(code: File) {
        withContext(Dispatchers.Main) { connection.startHosting() }
        val payload = connection.pairing.filterNotNull().first()
        code.writeText(payload.encode())
        stage("room_ready")
        val request = connection.joinRequest.filterNotNull().first()
        stage("approval")
        withContext(Dispatchers.Main) { connection.approveJoin(request, true) }
    }

    private suspend fun joinRoom(code: File) {
        val payload = decodePairingCode(code.readText().trim())
        code.delete()
        stage("join")
        withContext(Dispatchers.Main) { connection.join(payload) }
    }

    private suspend fun incoming(text: String): ChatMessage {
        val messages = chat.messages.first { list -> list.any { !it.isMine && it.text == text } }
        return messages.single { !it.isMine && it.text == text }
    }

    private suspend fun read(message: ChatMessage) {
        chat.messages.first { list -> list.singleOrNull { it.id == message.id }?.status == MessageStatus.Read }
    }

    private suspend fun messages(host: Boolean, marker: String) {
        val batch = List(4) { "Поезд 🚆 $marker #$it" }
        val reply = "Hello 👋 $marker"
        if (host) {
            val sent = batch.map { checkNotNull(chat.send(it)) }
            sent.forEach { read(it) }
            check(incoming(reply).replyTo == sent.last().id)
            stage("reply_received")
            chat.markRead()
            incoming("finish $marker")
        } else {
            val last = incoming(batch.last())
            check(chat.messages.value.filter { !it.isMine && it.text in batch }.map { it.text } == batch)
            stage("batch_received")
            chat.markRead()
            read(checkNotNull(chat.send(reply, last.id)))
            checkNotNull(chat.send("finish $marker"))
        }
    }
}
