package dev.trainchat.connect

import dev.trainchat.chat.SwitchableTransport
import dev.trainchat.crypto.DeviceIdentity
import dev.trainchat.crypto.SecureChannel
import dev.trainchat.diag.DiagnosticsLog
import dev.trainchat.net.TcpLink
import dev.trainchat.proto.Bye
import dev.trainchat.proto.CloseReason
import dev.trainchat.proto.DeviceInfo
import dev.trainchat.proto.MediaInfo
import dev.trainchat.proto.MessageSession
import dev.trainchat.proto.MessageSessionState
import dev.trainchat.proto.Role
import dev.trainchat.transport.Link
import dev.trainchat.util.bestEffort
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import kotlin.coroutines.ContinuationInterceptor
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.MainCoroutineDispatcher
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/** Одобренный гость: id и ключ подписи привязываются к токену установки. */
internal data class ApprovedGuest(val deviceId: String, val signingKey: String)

/**
 * Установка защищённого соединения: канал, Hello, подтверждение гостя у хоста
 * и ожидание `Welcome` у гостя.
 *
 * Вынесено из [ConnectionManager], чтобы жизненный цикл сессии и политика
 * допуска не смешивались в одном файле. Порядок шагов и тексты отказов
 * сохранены прежними.
 */
@Suppress("LongParameterList", "TooGenericExceptionCaught", "ThrowsCount")
internal class ConnectionEstablishment(
    private val scope: CoroutineScope,
    private val transport: SwitchableTransport,
    private val handshake: SessionHandshake,
    private val deviceName: String,
    private val localDeviceId: String,
    private val identity: DeviceIdentity,
    private val localMedia: () -> MediaInfo?,
    private val requireApproval: Boolean,
    private val authTokenForHello: (Role, ByteArray) -> String,
    private val approvedGuests: () -> ConcurrentHashMap<String, ApprovedGuest>,
    private val peerApproval: PeerApproval,
    private val approvalMutex: Mutex,
    private val setStatus: (ConnectionStatus) -> Unit,
) {
    private val workDispatcher: CoroutineDispatcher =
        (scope.coroutineContext[ContinuationInterceptor] as? CoroutineDispatcher)
            ?.takeUnless { it is MainCoroutineDispatcher }
            ?: Dispatchers.IO

    suspend fun establish(
        link: Link,
        psk: ByteArray,
        role: Role,
        isStillWanted: () -> Boolean = { true },
        pinnedHostSigningKey: String? = null,
        onHandshakeFinished: () -> Unit = {},
    ): ConnectionManager.Established {
        if (role == Role.GUEST || transport.participants.value.size <= 1) {
            setStatus(ConnectionStatus.Handshaking)
        }
        DiagnosticsLog.add("шифрование: начало (${role.name})")
        // D: гость, который подключился и молчит, не держит слот вечно.
        // Хост уже получил короткий таймаут на первый кадр из TcpServer;
        // перетирать его основным нельзя — иначе лимит не сработает.
        if (role == Role.GUEST) {
            (link as? TcpLink)?.setReadTimeout(HANDSHAKE_READ_TIMEOUT_MS)
        }

        val channel = SecureChannel(
            raw = link,
            psk = psk,
            role = role,
            scope = scope,
            workDispatcher = workDispatcher,
        )
        // Снимок карты на момент попытки: disconnect() заменяет карту целиком,
        // и поздний ответ старого рукопожатия не должен попасть в новую.
        val hostingApprovals = approvedGuests()
        val roomId = dev.trainchat.crypto.RoomId.signingIdOfPsk(psk)
        // v5-QR/история несут ключ хоста: проверяем строго в MessageSession.
        // Legacy QR и записи истории 2.4.0 без ключа — TOFU-пиннинг в
        // SettingsStore; ключ из v5 тоже сохраняем туда как fallback для
        // старых записей истории. Пин привязан к полному signing-id (256 бит),
        // а не к 32-битному UI roomId; SettingsStore сам читает legacy-ключ.
        val storedPin = if (role == Role.GUEST) {
            dev.trainchat.data.SettingsStore.pinnedHostKey(roomId)
        } else {
            null
        }
        val expectedHostKey = pinnedHostSigningKey ?: storedPin
        var attachedGuestSession: MessageSession? = null
        try {
            val session = handshake.open(channel, link, psk, pinnedPeerSigningKey = expectedHostKey) {
                DeviceInfo(
                    role = role,
                    name = deviceName,
                    media = localMedia(),
                    id = localDeviceId,
                    authToken = authTokenForHello(role, psk),
                    signingKey = identity.publicKeyBase64(),
                )
            }
            // PSK/Hello validation is complete: release the pre-auth slot now,
            // before a possibly long approval wait (the guest is authenticated).
            onHandshakeFinished()

            if (role == Role.HOST) {
                approveHostGuest(session, isStillWanted, hostingApprovals)
            } else {
                // MessageSession уже проверил ожидаемый ключ (QR/история/пин).
                // Теперь закрепляем фактически подтверждённый ключ в SettingsStore:
                // явный ключ из свежего v5 QR заменяет устаревший TOFU-pin (хост мог
                // перегенерировать signing key при том же PSK), а legacy TOFU без
                // ключа по-прежнему не допускает молчаливой смены ключа.
                val observed = session.peer.value?.signingKey.orEmpty()
                // Гонка с закрытием/новой попыткой: устаревшая попытка не
                // должна писать pin в настройки после смены комнаты.
                if (!isStillWanted()) throw ConnectionRejectedException("Комната закрыта")
                val pinned = if (pinnedHostSigningKey != null) {
                    dev.trainchat.data.SettingsStore.pinHostKey(roomId, observed)
                } else {
                    dev.trainchat.data.SettingsStore.pinHostKeyIfAbsent(roomId, observed)
                }
                if (!pinned) {
                    throw ConnectionRejectedException("Ключ хоста не совпал с сохранённым для этой комнаты")
                }
                awaitGuestWelcome(session, isStillWanted) { attachedGuestSession = it }
            }

            return ConnectionManager.Established(session = session, channel = channel)
        } catch (cancelled: CancellationException) {
            withContext(NonCancellable) {
                attachedGuestSession?.let { transport.detach(it) }
                bestEffort { channel.close() }
            }
            throw cancelled
        } catch (error: Throwable) {
            withContext(NonCancellable) {
                attachedGuestSession?.let { transport.detach(it) }
                bestEffort { channel.close() }
            }
            throw error
        }
    }

    @Suppress("ThrowsCount")
    private suspend fun approveHostGuest(
        session: MessageSession,
        isStillWanted: () -> Boolean,
        approvals: ConcurrentHashMap<String, ApprovedGuest>,
    ) {
        val peer = session.peer.value
        val peerToken = peer?.authToken?.takeIf { it.length in 32..64 }
        val approval = peer?.takeIf { it.id.isNotBlank() && it.signingKey.isNotBlank() }
            ?.let { ApprovedGuest(it.id, it.signingKey) }
        val alreadyApproved = peerToken != null &&
            approval != null &&
            approvals[peerToken] == approval
        if (requireApproval && !alreadyApproved) {
            approvalMutex.withLock {
                if (!isStillWanted()) throw ConnectionRejectedException("Комната закрыта")
                if (peerToken != null && approval != null && approvals[peerToken] == approval) {
                    return@withLock
                }
                val decided = peerApproval.await(
                    join = JoinRequest(peer = session.peer.value ?: DeviceInfo(role = Role.GUEST, name = "Гость")),
                    state = session.state,
                    timeoutMs = APPROVAL_TIMEOUT_MS,
                ) {
                    if (transport.participants.value.size <= 1) {
                        setStatus(ConnectionStatus.WaitingApproval)
                    }
                }
                if (decided == null) {
                    // Хост не успел ответить — это не отказ: гость
                    // должен повторить попытку, а не сдаться навсегда.
                    bestEffort { session.send(Bye(reason = CloseReason.ApprovalTimeout)) }
                    throw IOException("Хост не ответил на запрос подключения")
                }
                if (!decided) {
                    bestEffort { session.send(Bye(reason = CloseReason.JoinRejected)) }
                    throw ConnectionRejectedException("Подключение гостя отклонено")
                }
                if (!isStillWanted()) throw ConnectionRejectedException("Комната закрыта")
                if (peerToken != null && approval != null) approvals[peerToken] = approval
            }
        }
        if (!isStillWanted()) {
            // Комнату закрыли, пока шло рукопожатие: сообщаем гостю
            // причину, иначе он будет вечно пытаться переподключиться.
            bestEffort { session.send(Bye(reason = CloseReason.RoomClosed)) }
            throw ConnectionRejectedException("Комната закрыта")
        }
        if (session.state.value == MessageSessionState.Closed ||
            session.state.value == MessageSessionState.Failed ||
            session.peerClosed.value != null
        ) {
            // Гость уже отключился (таймаут сети/закрыл приложение):
            // не приветствуем мёртвую сессию — иначе на миг появится
            // фантомный участник и «гость присоединился/покинул».
            throw IOException("Сессия гостя закрылась до подтверждения")
        }
    }

    /**
     * Ждёт `Welcome` после attach. [onAttached] вызывается сразу после
     * подписки: при ошибке сессию нужно отцепить от транспорта.
     */
    @Suppress("ThrowsCount")
    private suspend fun awaitGuestWelcome(
        session: MessageSession,
        isStillWanted: () -> Boolean,
        onAttached: (MessageSession) -> Unit,
    ) {
        if (!isStillWanted()) {
            throw IOException("Попытка подключения устарела")
        }
        // Последний список участников доступен даже при позднем attach.
        transport.attach(session)
        onAttached(session)
        // Ждём дольше таймаута подтверждения у хоста: иначе гость
        // сдаётся раньше, чем хост успевает прислать Bye, и повторные
        // попытки встают в очередь за мёртвыми сессиями.
        val welcomed = withTimeoutOrNull(GUEST_WELCOME_TIMEOUT_MS) {
            merge(
                session.welcomeReceived.filter { it }.map { true },
                session.state
                    .filter {
                        it == MessageSessionState.Closed ||
                            it == MessageSessionState.Failed
                    }
                    .map { false },
            ).first()
        } ?: false
        if (!welcomed) {
            when (val reason = session.peerClosed.value) {
                // Хост не успел подтвердить: это временная ситуация,
                // гость должен повторить, а не считать комнату закрытой.
                CloseReason.ApprovalTimeout ->
                    throw IOException("Хост не подтвердил подключение вовремя")

                null ->
                    // Хост не ответил вовремя — возможно, проблема сети.
                    throw IOException("Хост не подтвердил подключение")

                else -> throw PeerClosedException(reason)
            }
        }
    }

    private companion object {
        const val APPROVAL_TIMEOUT_MS = 60_000L

        // Заведомо больше APPROVAL_TIMEOUT_MS: гость должен дождаться Bye
        // о таймауте подтверждения и уйти в retry, а не оборвать сессию сам.
        const val GUEST_WELCOME_TIMEOUT_MS = 90_000L
    }
}
