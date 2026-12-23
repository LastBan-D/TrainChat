package dev.trainchat.di

import dev.trainchat.chat.ChatRepository
import dev.trainchat.chat.ChatSessionBoundary
import dev.trainchat.connect.ConnectionManager
import dev.trainchat.connect.ConnectionStatus
import dev.trainchat.data.RoomHistoryRepository
import dev.trainchat.sync.SyncEngine
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

internal class ConnectionObserver(
    private val scope: CoroutineScope,
    private val connection: ConnectionManager,
    private val chat: ChatRepository,
    private val sync: SyncEngine,
    private val startService: (ConnectionStatus) -> Unit,
    private val stopService: () -> Unit,
) {
    private var sessionStartedAtMillis = 0L

    fun start() {
        scope.launch {
            connection.status.collect { status ->
                // Граница чат-сессии: Idle/RoomClosed/Failed и «комната без
                // собеседника» начинают новую; Connected её не сдвигает,
                // чтобы сообщения, набранные во время подключения, досылались.
                sessionStartedAtMillis = ChatSessionBoundary.next(
                    current = sessionStartedAtMillis,
                    status = status,
                    now = System.currentTimeMillis(),
                )
                when (status) {
                    ConnectionStatus.Idle,
                    ConnectionStatus.RoomClosed,
                    ConnectionStatus.Failed,
                    -> {
                        stopService()
                        sync.stop()
                    }

                    ConnectionStatus.Connected -> {
                        // История комнаты читается только после установки связи:
                        // чужой QR или неудачный join не должны её затирать.
                        startService(status)
                        sync.start()
                        connection.lastPayload.value?.takeIf { !it.hasWifi }?.let { payload ->
                            RoomHistoryRepository.rememberAsync(
                                payload = payload,
                                peerName = connection.peer.value?.name,
                                wasHost = connection.isHost,
                            )
                        }
                        // Всё, что не ушло во время обрыва, досылаем после reconnect.
                        // Границу захватываем в val: поле может смениться
                        // следующей эмиссией статуса раньше старта корутины.
                        // Retry/resend стартуют после публикации истории этого поколения.
                        val since = sessionStartedAtMillis
                        chat.activateRoomAndResume(sinceMillis = since)
                    }

                    ConnectionStatus.StartingHotspot,
                    ConnectionStatus.Hosting,
                    ConnectionStatus.Searching,
                    ConnectionStatus.Connecting,
                    ConnectionStatus.Handshaking,
                    ConnectionStatus.WaitingApproval,
                    ConnectionStatus.Reconnecting,
                    -> {
                        // Сервис поднимаем с момента создания комнаты, пока приложение
                        // на переднем плане: из фона Android не даст это сделать.
                        startService(status)
                        sync.stop()
                    }
                }
            }
        }
    }
}
