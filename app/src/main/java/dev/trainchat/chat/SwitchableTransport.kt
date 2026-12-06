package dev.trainchat.chat

import dev.trainchat.proto.Message
import dev.trainchat.proto.MessageSession
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.launch

/**
 * Транспорт, который умеет «пристёгивать» и «отстёгивать» живую сессию.
 *
 * Репозиторий чата создаётся один раз при старте приложения, а соединение
 * появляется и исчезает по ходу работы. Пока сессии нет — отправка падает
 * с понятной ошибкой, и сообщение честно получает статус «не отправлено».
 */
class SwitchableTransport(private val scope: CoroutineScope) : ChatTransport {

    private val _incoming = MutableSharedFlow<Message>(extraBufferCapacity = 256)
    override val incoming: Flow<Message> = _incoming.asSharedFlow()

    @Volatile
    private var session: MessageSession? = null

    private var bridge: Job? = null

    fun attach(newSession: MessageSession) {
        detach()
        session = newSession
        bridge = scope.launch {
            newSession.messages.collect { _incoming.emit(it) }
        }
    }

    fun detach() {
        bridge?.cancel()
        bridge = null
        session = null
    }

    override suspend fun send(message: Message) {
        val current = session ?: error("Нет подключения к собеседнику")
        current.send(message)
    }
}
