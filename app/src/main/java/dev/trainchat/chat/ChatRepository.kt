package dev.trainchat.chat

import androidx.annotation.VisibleForTesting
import dev.trainchat.crypto.DeviceIdentity
import dev.trainchat.crypto.MessageSigner
import dev.trainchat.crypto.SoftwareDeviceIdentity
import dev.trainchat.data.HistoryLoad
import dev.trainchat.data.MessageStore
import dev.trainchat.diag.DiagnosticsLog
import dev.trainchat.proto.ChatAck
import dev.trainchat.proto.ChatDelete
import dev.trainchat.proto.ChatEdit
import dev.trainchat.proto.ChatImageChunk
import dev.trainchat.proto.ChatMessageWire
import dev.trainchat.proto.Reaction
import dev.trainchat.proto.SystemEvent
import dev.trainchat.proto.Typing
import dev.trainchat.util.bestEffort
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * Состояние переписки: отправка, приём, статусы доставки и непрочитанные.
 *
 * Хранение пока в памяти; на следующем шаге сюда добавится Room + SQLCipher,
 * интерфейс от этого не изменится.
 */
@OptIn(FlowPreview::class)
class ChatRepository(
    private val transport: ChatTransport,
    private val scope: CoroutineScope,
    private val clock: () -> Long = System::currentTimeMillis,
    private val newId: () -> String = { UUID.randomUUID().toString() },
    private val store: MessageStore? = null,
    private val localId: String = "local",
    private val localName: String = "Я",
    /** Ключ подписи установки: авторство подтверждается им, а не id из сети. */
    private val identity: DeviceIdentity = SoftwareDeviceIdentity,
    /**
     * A7: если комната меняется, когда связь уже установлена, историю надо
     * прочитать сразу — второй коллектор в AppGraph может не прислать
     * повторный `Connected`. В тестах по умолчанию связи нет.
     */
    private val isConnected: () -> Boolean = { false },
    /**
     * Пауза перед записью истории на диск. В тестах уменьшается, чтобы не
     * ждать реальные 3 с на каждый прогон (см. PERSIST_DEBOUNCE_MS).
     */
    private val persistDebounceMs: Long = PERSIST_DEBOUNCE_MS,
    /**
     * Диспетчер для тяжёлых операций с фото (нарезка/склейка base64).
     * По умолчанию `Dispatchers.Default`, в тестах — тестовый, чтобы
     * `runCurrent()` видел результат без гонки по реальному времени.
     */
    private val imageDispatcher: CoroutineDispatcher = Dispatchers.Default,
    /**
     * Лимит дедуп-множеств (см. [MAX_TRACKED_IDS]). В тестах уменьшается,
     * чтобы проверить вытеснение без гонки десятков тысяч сообщений.
     */
    private val maxTrackedIds: Int = MAX_TRACKED_IDS,
) {
    init {
        require(maxTrackedIds > 0) { "maxTrackedIds должен быть положительным" }
    }

    private val _messages = MutableStateFlow<List<ChatMessage>>(emptyList())
    val messages: StateFlow<List<ChatMessage>> = _messages.asStateFlow()

    private val _unread = MutableStateFlow(0)
    val unread: StateFlow<Int> = _unread.asStateFlow()

    private val _peerTyping = MutableStateFlow(false)
    val peerTyping: StateFlow<Boolean> = _peerTyping.asStateFlow()

    /**
     * Множество строк с жёстким лимитом размера.
     *
     * Дедуп-множества растут от числа принятых сообщений: участник с PSK
     * может флудить уникальными id и реакциями, поэтому без лимита они
     * съедают память, пока `_messages` ограничен MAX_IN_MEMORY.
     *
     * Вытеснение — самого старого элемента: [LinkedHashSet], вставка в
     * конец, при превышении лимита удаляется первый через итератор
     * (порядок вставки, FIFO — повтор уже имеющегося элемента позицию
     * не обновляет).
     *
     * Методы синхронизированы: `seenReactions` и `receivedThisSession`
     * были `ConcurrentHashMap.newKeySet` и доступны из разных потоков,
     * поэтому один потокобезопасный класс закрывает все три множества.
     */
    private class BoundedStringSet(private val limit: Int) {
        private val items = LinkedHashSet<String>()

        /** @return true, если элемент новый; повтор уже имеющегося — false. */
        @Synchronized
        fun add(value: String): Boolean {
            if (!items.add(value)) return false
            // Вытесняем самое старое, пока не уложились в лимит.
            while (items.size > limit) {
                val oldest = items.iterator()
                if (!oldest.hasNext()) break
                oldest.next()
                oldest.remove()
            }
            return true
        }

        @Synchronized
        fun addAll(values: Collection<String>): Boolean {
            var added = false
            for (value in values) added = add(value) || added
            return added
        }

        @Synchronized
        operator fun contains(value: String): Boolean = items.contains(value)

        @Synchronized
        fun size(): Int = items.size

        @Synchronized
        fun clear() {
            items.clear()
        }
    }

    private val seen = BoundedStringSet(maxTrackedIds)

    /** Сборка фото: слоты плюс автор заголовка, чтобы чанки не подмешались. */
    private class PendingImage(
        val slots: Array<String?>,
        val senderId: String?,
    )

    private val pendingImages = mutableMapOf<String, PendingImage>()

    /** Реакции уже учтены: повтор от того же участника не накручивает счётчик. */
    private val seenReactions = BoundedStringSet(maxTrackedIds)
    private val pendingTimeouts = mutableMapOf<String, Job>()
    private var job: Job? = null
    private var persistJob: Job? = null
    private var loadJob: Job? = null

    /**
     * Удаление файла истории, запущенное [clear].
     *
     * Записи обязаны дождаться его завершения: иначе очистка на диске,
     * поставленная в очередь раньше, но выполнившаяся позже, стирала бы уже
     * сохранённые новые сообщения (флак `clear keeps the room writable`).
     * Поле пишется на Main, читается из IO-корутин — нужна видимость.
     */
    @Volatile
    private var storeClearJob: Job? = null
    private var typingStopJob: Job? = null
    private var typingExpireJob: Job? = null
    private var lastTypingSentAt = -10_000L

    /**
     * id входящих, реально полученных в этой сессии: только их подтверждаем прочитанными.
     * При вытеснении за лимит ack для старых id не отправляется — статус у
     * собеседника останется Delivered; на лимит памяти это не влияет.
     */
    private val receivedThisSession = BoundedStringSet(maxTrackedIds)

    /** Файл истории трогаем строго последовательно: load / save / clear. */
    private val storeMutex = Mutex()

    /** Переключения комнаты сериализованы: у функции есть точки приостановки. */
    private val switchMutex = Mutex()

    /** Текущая комната истории; null — комната ещё не выбрана. */
    @Volatile
    private var roomId: String? = null

    /**
     * Пока идёт загрузка истории новой комнаты, не пишем в файл: иначе
     * очистка при переключении успела бы затереть историю раньше загрузки.
     */
    @Volatile
    private var suppressPersist = false

    /** Поколение истории: очистка/смена комнаты отменяет устаревшую загрузку. */
    @Volatile
    private var historyGeneration = 0

    /**
     * A7: history.enc хранит историю только одной комнаты. Пока комната не
     * установила соединение, её файл трогать нельзя — иначе чужой QR или
     * неудачный join затирает историю предыдущей комнаты.
     */
    @Volatile
    private var roomLoaded = false

    /**
     * Комната уже была активирована в этом процессе. Позволяет писать
     * историю, даже если повторная загрузка ещё идёт (roomLoaded временно
     * false), и при этом не трогать файл чужой комнаты, к которой не было
     * ни одного успешного activateRoom.
     */
    @Volatile
    private var roomActive = false

    /** Чтение истории текущей комнаты не удалось: запись запрещена. */
    @Volatile
    private var loadFailed = false

    fun start() {
        if (job != null) return

        store?.let { messageStore ->
            persistJob = scope.launch(Dispatchers.IO) {
                _messages
                    .debounce(persistDebounceMs)
                    .collect { snapshot ->
                        // Без комнаты сохранять некуда: история не должна
                        // всплывать в следующей комнате.
                        val room = roomId ?: return@collect
                        if (suppressPersist || loadFailed) return@collect
                        // Файл принадлежит комнате только после успешной
                        // активации. Для уже активной комнаты писать можно
                        // и во время перезагрузки истории (roomLoaded=false).
                        if (!roomLoaded && !roomActive) return@collect
                        val generation = historyGeneration

                        // A7: пустой снапшот может прийти из switchRoom —
                        // это очистка состояния, а не удаление истории.
                        // history.enc хранит историю только одной комнаты,
                        // поэтому writable только если файл уже принадлежит
                        // этой комнате. Иначе пишем поверх чужой истории.
                        if (snapshot.isEmpty()) {
                            val outcome = runCatching {
                                storeMutex.withLock { messageStore.loadOutcome(room) }
                            }.getOrDefault(HistoryLoad.Error)
                            if (outcome !is HistoryLoad.Loaded) return@collect
                        }

                        // Сначала завершаем очистку диска: иначе она может
                        // выполниться после этой записи и стереть историю.
                        storeClearJob?.join()
                        bestEffort {
                            storeMutex.withLock {
                                // Пока снапшот ждал debounce, комнату могли
                                // сменить, а историю — очистить: чужое или
                                // устаревшее состояние под новым id не пишем.
                                if (generation != historyGeneration) return@withLock
                                if (roomId != room || suppressPersist || loadFailed) return@withLock
                                if (snapshot != _messages.value) return@withLock
                                messageStore.save(
                                    roomId = room,
                                    messages = compactImages(snapshot.takeLast(MAX_STORED)),
                                )
                            }
                        }
                    }
            }
        }

        job = scope.launch {
            transport.incoming.collect { message ->
                when (message) {
                    is ChatMessageWire -> onIncoming(message)
                    is ChatAck -> onAck(message)
                    is ChatImageChunk -> onImageChunk(message)
                    is Typing -> onTyping(message.active)
                    is ChatEdit -> onEdit(message)
                    is ChatDelete -> onDelete(message.id, message.senderId)
                    is Reaction -> onReaction(message)
                    is SystemEvent -> onSystem(message)
                    else -> Unit
                }
            }
        }
    }

    /**
     * Переключение истории на комнату [newRoomId].
     *
     * Для той же комнаты (переподключение) ничего не делает. Для другой —
     * сохраняет историю старой комнаты **полностью** (debounce 3 с мог не
     * успеть), очищает сообщения и непрочитанные и ждёт установки связи.
     * Сам файл новой комнаты не трогается до [activateRoom]: чужой QR или
     * неудачный join не должны затирать историю предыдущей комнаты.
     *
     * Запись идёт в IO без блокировки Main. Если во время сохранения пришло
     * новое сообщение, оно тоже попадёт в файл: цикл повторяется, пока
     * память не стабилизируется, и только потом очищается.
     */
    suspend fun switchRoom(newRoomId: String) {
        // Между снапшотом и очисткой есть точки приостановки (запись в IO),
        // поэтому две одновременные смены комнаты не должны перемешиваться.
        switchMutex.withLock {
            val room = newRoomId.trim()
            if (room.isEmpty() || room == roomId) return@withLock

            val messageStore = store
            val oldRoom = roomId

            // Гасим запись ДО смены roomId и ДО снапшота: иначе «висящая»
            // debounce-эмиссия прошлой комнаты могла бы сохранить её историю
            // под новым id, а сообщение между снапшотом и сменой — пропасть.
            if (messageStore != null) suppressPersist = true

            // Очистку ждём до любых проверок состояния: `clear()` сбрасывает
            // `roomLoaded`, и раньше join внутри условия ниже пропускался.
            // Тогда очистка видела уже новое поколение и молча ничего не
            // удаляла — «Очистить историю» + смена комнаты не работали.
            storeClearJob?.join()

            // В history.enc только одна комната, поэтому новая история не
            // должна записаться раньше старой. Debounce мог не успеть
            // сохранить последние сообщения — пишем снапшот целиком. Пустую
            // историю не сохраняем: это не удаление, а отсутствие комнаты
            // (очистка — [clear]).
            var messagesCleared = false
            if (messageStore != null && oldRoom != null && roomLoaded && !loadFailed) {
                while (true) {
                    currentCoroutineContext().ensureActive()
                    // Смена комнаты пишет под тем же файлом: очистка,
                    // запущенная раньше, не должна стереть этот снапшот.
                    storeClearJob?.join()
                    val snapshot = _messages.value
                    if (snapshot.isEmpty()) break
                    val persisted = try {
                        withContext(Dispatchers.IO) {
                            storeMutex.withLock {
                                val messages = compactImages(snapshot.takeLast(MAX_STORED))
                                if (messages.isNotEmpty()) messageStore.save(oldRoom, messages)
                            }
                        }
                        true
                    } catch (c: CancellationException) {
                        // Отмена — не сбой записи: комнату не переключаем и
                        // возвращаем обычную запись старой комнате.
                        if (roomId == oldRoom) suppressPersist = false
                        throw c
                    } catch (_: Throwable) {
                        false
                    }
                    // Сбой записи не должен висеть в бесконечном цикле.
                    if (!persisted) break
                    // Забираем ровно тот снапшот, который записали; если во
                    // время записи пришло сообщение — цикл допишет и его.
                    if (_messages.compareAndSet(snapshot, emptyList())) {
                        messagesCleared = true
                        break
                    }
                }
            }

            historyGeneration += 1
            roomId = room
            // Подписи привязаны к комнате: транспорт проверяет их тем же id.
            transport.setRoomId(room)
            roomLoaded = false
            roomActive = false
            loadFailed = false
            lastTypingSentAt = -10_000L
            if (!messagesCleared) _messages.value = emptyList()
            _unread.value = 0
            _peerTyping.value = false
            seen.clear()
            seenReactions.clear()
            receivedThisSession.clear()
            pendingImages.clear()
            pendingTimeouts.values.forEach { it.cancel() }
            pendingTimeouts.clear()
            typingStopJob?.cancel()
            typingExpireJob?.cancel()
            loadJob?.cancel()
            loadJob = null

            // Комната уже в Connected, а повторного события status может не
            // быть. Не загружаем историю «в пустоту» — только при связи.
            if (isConnected()) activateRoom()
        }
    }

    /**
     * Комната установила соединение — теперь можно прочитать её историю.
     * Вызывается из AppGraph при `ConnectionStatus.Connected`.
     */
    fun activateRoom() {
        val messageStore = store ?: return
        val room = roomId ?: return
        if (roomLoaded) return
        // Загрузка началась — комната считается активной: сообщения,
        // пришедшие во время чтения файла, можно сохранять.
        roomActive = true

        val generation = historyGeneration
        loadJob?.cancel()
        loadJob = scope.launch(Dispatchers.IO) {
            // Сначала завершаем очистку: иначе чтение вернёт только что
            // удалённую историю (поколение при этом ещё не менялось).
            storeClearJob?.join()
            val outcome = runCatching {
                storeMutex.withLock { messageStore.loadOutcome(room) }
            }.getOrDefault(HistoryLoad.Error)

            var loaded: List<ChatMessage> = emptyList()
            val merged = withContext(Dispatchers.Main.immediate) {
                // Пока шла загрузка, комнату могли сменить или очистить.
                if (generation != historyGeneration || roomId != room) return@withContext null
                if (outcome is HistoryLoad.Error) {
                    // Файл битый/ключ отозван: не перезаписываем его,
                    // и запрещаем запись до следующей смены комнаты.
                    loadFailed = true
                    roomActive = false
                    suppressPersist = false
                    DiagnosticsLog.add(
                        "история: файл комнаты $room не прочитан — запись отключена до «Очистить историю»",
                    )
                    return@withContext null
                }
                loaded = (outcome as? HistoryLoad.Loaded)?.messages.orEmpty()
                // Сообщения, пришедшие за время загрузки, не теряем.
                // update(), а не чтение + присваивание: send() может добавить
                // сообщение между этими шагами на другом потоке, и простое
                // присваивание затёрло бы его пустым снапшотом.
                var all: List<ChatMessage> = emptyList()
                _messages.update { current ->
                    all = capImageMemory(
                        (loaded + current)
                            .associateBy { it.id }
                            .values
                            .sortedWith(compareBy({ it.sentAtMillis }, { it.id }))
                            .takeLast(MAX_IN_MEMORY),
                    )
                    all
                }
                seen.addAll(all.map { it.id })
                _unread.value = all.count {
                    !it.isMine && !it.isSystem && it.status != MessageStatus.Read
                }
                roomLoaded = true
                loadFailed = false
                suppressPersist = false
                all
            }

            // Пустая history.enc — это отсутствие истории, а не повод её
            // создавать: пока в комнате нет сообщений, файл не трогаем.
            // Если за время загрузки ничего не пришло, перезапись не нужна.
            if (merged.isNullOrEmpty() || merged == loaded) return@launch
            // Очистка диска должна завершиться до перезаписи истории.
            storeClearJob?.join()
            bestEffort {
                storeMutex.withLock {
                    if (generation != historyGeneration || roomId != room || suppressPersist || loadFailed) {
                        return@withLock
                    }
                    if (merged != _messages.value) return@withLock
                    messageStore.save(room, compactImages(merged.takeLast(MAX_STORED)))
                }
            }
        }
    }

    /** @return отправленное сообщение с итоговым статусом либо null для пустой/слишком длинной строки. */
    suspend fun send(text: String, replyTo: String? = null): ChatMessage? {
        val body = text.trim()
        if (body.isEmpty() || body.length > MAX_TEXT_CHARS) return null

        val message = ChatMessage(
            id = newId(),
            text = body,
            sentAtMillis = clock(),
            isMine = true,
            status = MessageStatus.Sending,
            replyTo = replyTo,
            senderId = localId,
            senderName = localName,
        )
        append(message)

        return try {
            transport.send(
                signChatMessage(
                    ChatMessageWire(
                        id = message.id,
                        text = message.text,
                        sentAtMillis = message.sentAtMillis,
                        replyTo = replyTo,
                        senderId = localId,
                        senderName = localName,
                    ),
                ),
            )
            updateStatus(message.id, MessageStatus.Sent)
            message.copy(status = MessageStatus.Sent)
        } catch (cancelled: CancellationException) {
            // Отмена (таймаут быстрого ответа/уход из приложения) не должна
            // оставлять вечный статус «отправляется»: разрешаем retry.
            updateStatus(message.id, MessageStatus.Failed)
            throw cancelled
        } catch (_: Throwable) {
            updateStatus(message.id, MessageStatus.Failed)
            message.copy(status = MessageStatus.Failed)
        }
    }

    /** Отправка фотографии: большая картинка режется на части по лимиту кадра. */
    suspend fun sendImage(
        base64: String,
        caption: String = "",
        replyTo: String? = null,
    ): ChatMessage? {
        if (base64.isBlank() || base64.length > MAX_IMAGE_BASE64) return null

        val text = caption.trim().take(MAX_TEXT_CHARS)
        val message = ChatMessage(
            id = newId(),
            text = text,
            sentAtMillis = clock(),
            isMine = true,
            status = MessageStatus.Sending,
            replyTo = replyTo,
            imageBase64 = base64,
            senderId = localId,
            senderName = localName,
        )
        append(message)

        return try {
            // Тяжёлая нарезка и подпись чанков (Keystore — IPC) уходят с
            // главного потока: 2 МБ текста на Main — jank. Внутри try:
            // отмена на этой точке не должна оставлять сообщение в `Sending`.
            val chunks = withContext(imageDispatcher) {
                val parts = splitByUtf8Bytes(base64, IMAGE_CHUNK_BYTES)
                parts.mapIndexed { index, part ->
                    signChunk(
                        ChatImageChunk(
                            messageId = message.id,
                            index = index,
                            total = parts.size,
                            data = part,
                            senderId = localId,
                        ),
                    )
                }
            }

            transport.send(
                signChatMessage(
                    ChatMessageWire(
                        id = message.id,
                        text = text,
                        sentAtMillis = message.sentAtMillis,
                        replyTo = replyTo,
                        imageChunks = chunks.size,
                        senderId = localId,
                        senderName = localName,
                    ),
                ),
            )
            chunks.forEach { chunk ->
                transport.send(chunk)
            }
            updateStatus(message.id, MessageStatus.Sent)
            message.copy(status = MessageStatus.Sent)
        } catch (cancelled: CancellationException) {
            updateStatus(message.id, MessageStatus.Failed)
            throw cancelled
        } catch (error: Throwable) {
            updateStatus(message.id, MessageStatus.Failed)
            message.copy(status = MessageStatus.Failed)
        }
    }

    /** Открыли чат: сбрасываем бейдж и подтверждаем прочтение собеседнику. */
    suspend fun markRead() {
        _unread.value = 0
        // Фиксируем и сообщения, и id для подтверждения до отправки:
        // switchRoom во время цикла не должен отправить ack другому собеседнику.
        val toAck = _messages.value
            .filter { !it.isMine && !it.isSystem && it.status != MessageStatus.Read }
        val ackIds = toAck.filter { it.id in receivedThisSession }.map { it.id }
        val room = roomId
        toAck.forEach { message -> updateStatus(message.id, MessageStatus.Read) }
        // Прочитанное из истории (не полученное в этой сессии) помечаем
        // локально, но собеседнику не подтверждаем: за его часами мы не
        // следим, а в новой комнате это вообще другое устройство.
        ackIds.forEach { id ->
            if (roomId == room) {
                bestEffort { transport.send(ChatAck(id = id, read = true)) }
            }
        }
    }

    fun close() {
        // B: сначала фиксируем последние сообщения, потом отменяем задачи.
        requestFlush()
        job?.cancel()
        persistJob?.cancel()
        loadJob?.cancel()
        typingStopJob?.cancel()
        typingExpireJob?.cancel()
        job = null
        persistJob = null
        loadJob = null
        // Отменённая загрузка не успеет снять флаги; без сброса повторный
        // start() навсегда перестал бы сохранять историю.
        suppressPersist = false
        loadFailed = false
        roomActive = false
    }

    /**
     * B: немедленно сбросить историю на диск, не дожидаясь debounce.
     * Вызывается при уходе в фон (ON_STOP/onPause) и в [close].
     */
    fun requestFlush() {
        val messageStore = store ?: return
        val room = roomId ?: return
        val snapshot = _messages.value
        if (snapshot.isEmpty()) return
        if (loadFailed || (!roomLoaded && !roomActive)) return
        val generation = historyGeneration
        scope.launch(Dispatchers.IO) {
            withContext(NonCancellable) {
                // Сначала дожидаемся удаления файла: запись не должна
                // проиграть гонку очистке, поставленной раньше.
                storeClearJob?.join()
                bestEffort {
                    storeMutex.withLock {
                        if (generation != historyGeneration) return@withLock
                        if (roomId != room || suppressPersist || loadFailed) return@withLock
                        // Пока ждали лок, могло прийти новое сообщение: старый
                        // снапшот не должен затереть более свежий (его запишет
                        // следующий debounce).
                        if (snapshot != _messages.value) return@withLock
                        messageStore.save(room, compactImages(snapshot.takeLast(MAX_STORED)))
                    }
                }
            }
        }
    }

    /**
     * Дождаться финальной записи. Не дублирует [requestFlush]: тот лишь
     * планирует запись без блокировки, а этот нужен тестам debounce и явным
     * сценариям выхода, где важно дождаться результата на диске.
     */
    suspend fun flushNow() {
        val messageStore = store ?: return
        val room = roomId ?: return
        if (_messages.value.isEmpty()) return
        if (loadFailed || (!roomLoaded && !roomActive)) return
        withContext(Dispatchers.IO + NonCancellable) {
            // Очистка диска, запущенная раньше, должна завершиться до новой
            // записи: иначе она сотрёт только что сохранённые сообщения.
            // join — внутри NonCancellable: отмена вызывающего не должна
            // оставить «полузаписанное» состояние.
            storeClearJob?.join()
            // Поколение и снапшот читаем после join: clear() между ними
            // иначе пропустил бы снапшот «до очистки» на диск.
            val generation = historyGeneration
            val snapshot = _messages.value
            if (snapshot.isEmpty()) return@withContext
            storeMutex.withLock {
                if (generation != historyGeneration) return@withLock
                if (roomId != room || suppressPersist || loadFailed) return@withLock
                // Пока ждали лок, могло прийти новое сообщение: старый
                // снапшот не должен затереть более свежий.
                if (snapshot != _messages.value) return@withLock
                messageStore.save(room, compactImages(snapshot.takeLast(MAX_STORED)))
            }
        }
    }

    /** Полная очистка истории (файл на диске тоже). */
    fun clear() {
        // Устаревшая загрузка, начатая до очистки, не должна вернуть историю.
        historyGeneration += 1
        loadJob?.cancel()
        loadJob = null
        suppressPersist = false
        loadFailed = false
        roomLoaded = false
        // Файл удалён, но комната остаётся активной: иначе после «Очистить
        // историю» при живом соединении новые сообщения жили бы только
        // в памяти (повторного Connected не будет, activateRoom не позовут).
        roomActive = isConnected()
        val generation = historyGeneration
        lastTypingSentAt = -10_000L
        _messages.value = emptyList()
        _unread.value = 0
        _peerTyping.value = false
        seen.clear()
        seenReactions.clear()
        receivedThisSession.clear()
        pendingImages.clear()
        pendingTimeouts.values.forEach { it.cancel() }
        pendingTimeouts.clear()
        typingStopJob?.cancel()
        typingExpireJob?.cancel()
        storeClearJob = store?.let { messageStore ->
            scope.launch(Dispatchers.IO) {
                bestEffort {
                    storeMutex.withLock {
                        // Запись, поставленная в очередь до очистки, не должна
                        // воскресить историю после удаления файла.
                        if (generation != historyGeneration) return@withLock
                        messageStore.clear()
                    }
                }
            }
        }
    }

    /** Вызывать на каждый ввод: не чаще раза в 2 с уходит «печатает». */
    fun notifyTyping() {
        val now = clock()
        if (now - lastTypingSentAt >= TYPING_SEND_INTERVAL_MS) {
            lastTypingSentAt = now
            scope.launch {
                bestEffort {
                    transport.send(Typing(active = true, senderId = localId, senderName = localName))
                }
            }
        }

        typingStopJob?.cancel()
        typingStopJob = scope.launch {
            delay(TYPING_STOP_MS)
            bestEffort {
                transport.send(Typing(active = false, senderId = localId, senderName = localName))
            }
        }
    }

    /** Редактирование своего текстового сообщения. */
    suspend fun edit(id: String, newText: String) {
        val trimmed = newText.trim()
        if (trimmed.isEmpty()) return

        val message = _messages.value.firstOrNull { it.id == id } ?: return
        if (!message.isMine || message.imageBase64 != null) return

        _messages.value = _messages.value.map {
            if (it.id == id) it.copy(text = trimmed) else it
        }
        bestEffort {
            transport.send(
                signEdit(ChatEdit(id = id, text = trimmed, senderId = localId)),
            )
        }
    }

    /**
     * После восстановления связи досылаем всё, что не ушло **в этой сессии**.
     *
     * @param sinceMillis начало текущей сессии: сообщения, оставшиеся
     *        `Failed` с прошлой комнаты, не должны уйти новому собеседнику.
     */
    suspend fun retryFailed(sinceMillis: Long = 0L) {
        _messages.value
            .filter {
                it.isMine &&
                    it.status == MessageStatus.Failed &&
                    it.sentAtMillis >= sinceMillis
            }
            .map { it.id }
            .forEach { retry(it) }
    }

    /** Повторная отправка «не отправленного» сообщения. */
    suspend fun retry(id: String) {
        val message = _messages.value.firstOrNull { it.id == id } ?: return
        if (!message.isMine || message.status != MessageStatus.Failed) return

        updateStatus(id, MessageStatus.Sending)
        try {
            if (message.imageBase64 != null) {
                val chunks = withContext(imageDispatcher) {
                    val parts = splitByUtf8Bytes(message.imageBase64, IMAGE_CHUNK_BYTES)
                    parts.mapIndexed { index, part ->
                        signChunk(
                            ChatImageChunk(
                                messageId = message.id,
                                index = index,
                                total = parts.size,
                                data = part,
                                senderId = localId,
                            ),
                        )
                    }
                }
                transport.send(
                    signChatMessage(
                        ChatMessageWire(
                            id = message.id,
                            text = message.text,
                            sentAtMillis = message.sentAtMillis,
                            replyTo = message.replyTo,
                            imageChunks = chunks.size,
                            senderId = localId,
                            senderName = localName,
                        ),
                    ),
                )
                chunks.forEach { chunk ->
                    transport.send(chunk)
                }
            } else {
                transport.send(
                    signChatMessage(
                        ChatMessageWire(
                            id = message.id,
                            text = message.text,
                            sentAtMillis = message.sentAtMillis,
                            replyTo = message.replyTo,
                            senderId = localId,
                            senderName = localName,
                        ),
                    ),
                )
            }
            updateStatus(id, MessageStatus.Sent)
        } catch (cancelled: CancellationException) {
            updateStatus(id, MessageStatus.Failed)
            throw cancelled
        } catch (_: Throwable) {
            updateStatus(id, MessageStatus.Failed)
        }
    }

    /** Удаление: своё сообщение удаляется и у собеседника, чужое — только локально. */
    suspend fun delete(id: String) {
        val message = _messages.value.firstOrNull { it.id == id } ?: return
        removeMessage(id)
        if (message.isMine) {
            bestEffort {
                transport.send(
                    signDelete(ChatDelete(id = id, senderId = localId)),
                )
            }
        }
    }

    private suspend fun onIncoming(wire: ChatMessageWire) {
        if (wire.id.isBlank() || wire.id.length > MAX_ID_CHARS) return
        if (wire.text.length > MAX_WIRE_TEXT_CHARS) return

        val isNew = seen.add(wire.id)
        // Ищем всегда: id мог быть вытеснен из seen лимитом, а сообщение
        // всё ещё лежать в _messages — повтор не должен создать вторую строку.
        val existing = _messages.value.firstOrNull { it.id == wire.id }
        val fresh = isNew && existing == null

        // Повтор уже доставленного сообщения игнорируем. Исключение — фото,
        // которое не собралось: retry должен иметь право заново создать слоты.
        if (!fresh && (existing == null || existing.imageBase64 != null)) return

        val chunkCount = wire.imageChunks?.takeIf { it in 1..MAX_IMAGE_CHUNKS }

        if (fresh) {
            if (wire.senderId != localId) receivedThisSession.add(wire.id)
            append(
                ChatMessage(
                    id = wire.id,
                    text = wire.text,
                    sentAtMillis = wire.sentAtMillis,
                    // E: «моё» определяется тем, что сообщение создано
                    // локально, а не полем senderId из сети. Иначе гость
                    // мог подставить чужой id и выдать себя за собеседника.
                    isMine = false,
                    status = MessageStatus.Delivered,
                    replyTo = wire.replyTo,
                    imageBase64 = wire.imageBase64,
                    senderId = wire.senderId,
                    senderName = wire.senderName?.take(dev.trainchat.proto.MAX_DEVICE_NAME_CHARS),
                ),
            )
            _unread.value += 1
            bestEffort { transport.send(ChatAck(id = wire.id)) }
        } else if (chunkCount == null) {
            // Уже известное сообщение без валидного описания фото не чиним.
            return
        }

        if (chunkCount != null && (isNew || existing?.imageBase64 == null)) {
            // Ограничиваем число одновременных сборок: иначе поток заголовков
            // от собеседника может съесть память ещё до прихода самих чанков.
            if (pendingImages.size >= MAX_PENDING_IMAGES && !pendingImages.containsKey(wire.id)) {
                return
            }
            pendingImages[wire.id] = PendingImage(
                slots = arrayOfNulls(chunkCount),
                senderId = wire.senderId,
            )
            pendingTimeouts.remove(wire.id)?.cancel()
            pendingTimeouts[wire.id] = scope.launch {
                delay(IMAGE_TRANSFER_TIMEOUT_MS)
                pendingImages.remove(wire.id)
                pendingTimeouts.remove(wire.id)
            }
        }
    }

    private fun onAck(ack: ChatAck) {
        if (ack.id.isBlank() || ack.id.length > MAX_ID_CHARS) return
        // Подтверждать можно только собственные сообщения: иначе участник
        // помечает прочитанными чужие и сбивает статусы у всех.
        val message = _messages.value.firstOrNull { it.id == ack.id } ?: return
        if (!message.isMine) return
        updateStatus(ack.id, if (ack.read) MessageStatus.Read else MessageStatus.Delivered)
    }

    private fun onTyping(active: Boolean) {
        _peerTyping.value = active
        typingExpireJob?.cancel()
        if (active) {
            typingExpireJob = scope.launch {
                delay(TYPING_EXPIRE_MS)
                _peerTyping.value = false
            }
        }
    }

    private fun onEdit(edit: ChatEdit) {
        if (edit.id.isBlank() || edit.id.length > MAX_ID_CHARS) return
        if (edit.text.length > MAX_WIRE_TEXT_CHARS) return
        if (edit.senderId != null && edit.senderId.length > MAX_ID_CHARS) return
        val message = _messages.value.firstOrNull { it.id == edit.id } ?: return
        if (message.isMine || message.isSystem) return
        // Правку подтверждает только автор: legacy-сообщения без senderId
        // из сети не редактируются, иначе любой участник переписал бы их всем.
        if (message.senderId.isNullOrBlank() || edit.senderId != message.senderId) return
        _messages.value = _messages.value.map {
            if (it.id == edit.id) it.copy(text = edit.text) else it
        }
    }

    private fun onDelete(id: String, senderId: String?) {
        if (id.isBlank() || id.length > MAX_ID_CHARS) return
        if (senderId != null && senderId.length > MAX_ID_CHARS) return
        val message = _messages.value.firstOrNull { it.id == id } ?: return
        // Служебные сообщения («X присоединился») созданы без senderId:
        // иначе любой участник мог бы удалить или переписать их всем.
        if (message.isMine || message.isSystem) return
        // Удаление подтверждает только автор; без автора из сети — не удаляем.
        if (message.senderId.isNullOrBlank() || senderId != message.senderId) return
        removeMessage(id)
    }

    private fun signChatMessage(wire: ChatMessageWire): ChatMessageWire = wire.copy(
        senderKey = identity.publicKeyBase64(),
        signature = identity.sign(
            MessageSigner.chatPayload(
                roomId = roomId.orEmpty(),
                senderId = wire.senderId.orEmpty(),
                id = wire.id,
                sentAtMillis = wire.sentAtMillis,
                replyTo = wire.replyTo,
                text = wire.text,
                imageBase64 = wire.imageBase64,
                imageChunks = wire.imageChunks,
            ),
        ),
    )

    private fun signChunk(chunk: ChatImageChunk): ChatImageChunk = chunk.copy(
        senderKey = identity.publicKeyBase64(),
        signature = identity.sign(
            MessageSigner.chunkPayload(
                roomId = roomId.orEmpty(),
                senderId = chunk.senderId.orEmpty(),
                messageId = chunk.messageId,
                index = chunk.index,
                total = chunk.total,
                data = chunk.data,
            ),
        ),
    )

    private fun signEdit(edit: ChatEdit): ChatEdit = edit.copy(
        senderKey = identity.publicKeyBase64(),
        signature = identity.sign(
            MessageSigner.editPayload(
                roomId = roomId.orEmpty(),
                senderId = edit.senderId.orEmpty(),
                id = edit.id,
                text = edit.text,
            ),
        ),
    )

    private fun signDelete(delete: ChatDelete): ChatDelete = delete.copy(
        senderKey = identity.publicKeyBase64(),
        signature = identity.sign(
            MessageSigner.deletePayload(
                roomId = roomId.orEmpty(),
                senderId = delete.senderId.orEmpty(),
                id = delete.id,
            ),
        ),
    )

    private fun signReaction(reaction: Reaction): Reaction = reaction.copy(
        senderKey = identity.publicKeyBase64(),
        signature = identity.sign(
            MessageSigner.reactionPayload(
                roomId = roomId.orEmpty(),
                senderId = reaction.senderId.orEmpty(),
                messageId = reaction.messageId,
                emoji = reaction.emoji,
            ),
        ),
    )

    private fun removeMessage(id: String) {
        _messages.value = _messages.value.filterNot { it.id == id }
        pendingImages.remove(id)
    }

    suspend fun react(id: String, emoji: String) {
        if (emoji.isBlank() || emoji.length > 8) return
        val message = _messages.value.firstOrNull { it.id == id } ?: return
        val updated = message.reactions.toMutableMap()
        updated[emoji] = (updated[emoji] ?: 0) + 1
        _messages.value = _messages.value.map {
            if (it.id == id) it.copy(reactions = updated) else it
        }
        bestEffort {
            transport.send(
                signReaction(Reaction(id, emoji, senderId = localId, senderName = localName)),
            )
        }
    }

    private fun onReaction(reaction: Reaction) {
        if (reaction.messageId.isBlank() || reaction.messageId.length > MAX_ID_CHARS) return
        if (reaction.emoji.isBlank() || reaction.emoji.length > 8) return
        // Длина senderId ограничивается до построения ключа: иначе длинный id
        // из сети съедает бюджет seenReactions и приводит к OOM.
        val senderId = reaction.senderId.orEmpty()
        if (senderId.length > MAX_ID_CHARS) return
        // Сначала ищем сообщение: реакция на неизвестный id не должна занимать
        // слот дедуп-множества, иначе флуд несуществующими id снова растит память.
        val message = _messages.value.firstOrNull { it.id == reaction.messageId } ?: return
        // Один участник — один голос: иначе повтор той же реакции бесконечно
        // накручивает счётчик.
        val key = "$senderId|${reaction.messageId}|${reaction.emoji}"
        if (!seenReactions.add(key)) return
        val next = message.reactions.toMutableMap()
        next[reaction.emoji] = (next[reaction.emoji] ?: 0) + 1
        _messages.value = _messages.value.map {
            if (it.id == reaction.messageId) it.copy(reactions = next) else it
        }
    }

    private fun onSystem(event: SystemEvent) {
        val actor = event.actorName?.takeIf { it.isNotBlank() } ?: "Участник"
        val text = when (event.kind) {
            "join" -> "$actor присоединился к комнате"
            "leave" -> "$actor покинул комнату"
            "play" -> "$actor запустил воспроизведение"
            "pause" -> "$actor поставил на паузу"
            else -> return
        }
        append(
            ChatMessage(
                id = newId(),
                text = text,
                sentAtMillis = clock(),
                isMine = false,
                status = MessageStatus.Sent,
                senderName = actor,
                isSystem = true,
            ),
        )
    }

    private suspend fun onImageChunk(chunk: ChatImageChunk) {
        val pending = pendingImages[chunk.messageId] ?: return
        // Чанк должен прийти от автора заголовка: иначе другой участник,
        // узнав id, мог бы подмешать свои данные в чужое фото.
        if (chunk.senderId != null &&
            pending.senderId != null &&
            chunk.senderId != pending.senderId
        ) {
            return
        }
        val slots = pending.slots
        if (chunk.total != slots.size) return
        if (chunk.index !in slots.indices) return
        if (chunk.data.length > IMAGE_CHUNK_BYTES + 16) return

        slots[chunk.index] = chunk.data
        if (slots.all { it != null }) {
            // Склейка до 2 МБ base64 — не на Main: иначе отправка/приём
            // фото вызывает jank или ANR.
            val assembled = withContext(imageDispatcher) {
                slots.joinToString(separator = "") { it.orEmpty() }
            }
            if (assembled.length > MAX_IMAGE_BASE64) {
                pendingImages.remove(chunk.messageId)
                pendingTimeouts.remove(chunk.messageId)?.cancel()
                return
            }
            pendingImages.remove(chunk.messageId)
            pendingTimeouts.remove(chunk.messageId)?.cancel()
            _messages.value = capImageMemory(
                _messages.value.map { message ->
                    if (message.id == chunk.messageId) {
                        message.copy(imageBase64 = assembled)
                    } else {
                        message
                    }
                },
            )
        }
    }

    private fun append(message: ChatMessage) {
        if (message.isMine) seen.add(message.id)
        val updated = (_messages.value + message)
            .sortedWith(compareBy({ it.sentAtMillis }, { it.id }))

        // Держим в памяти ограниченное окно, иначе долгая сессия съест RAM.
        val limited = if (updated.size > MAX_IN_MEMORY) {
            updated.takeLast(MAX_IN_MEMORY)
        } else {
            updated
        }
        _messages.value = capImageMemory(limited)
    }

    /**
     * Фото в памяти ограничены не только количеством сообщений: base64 от
     * 1000 сообщений — это гигабайты. Старые картинки вытесняем, текст и
     * метаданные сообщений остаются.
     */
    private fun capImageMemory(messages: List<ChatMessage>): List<ChatMessage> {
        var total = messages.sumOf { it.imageBase64?.length ?: 0 }
        if (total <= MAX_IN_MEMORY_IMAGE_CHARS) return messages
        val result = messages.toMutableList()
        for (index in result.indices) {
            val image = result[index].imageBase64 ?: continue
            if (total <= MAX_IN_MEMORY_IMAGE_CHARS) break
            total -= image.length
            result[index] = result[index].copy(imageBase64 = null)
        }
        return result
    }

    private fun updateStatus(id: String, status: MessageStatus) {
        _messages.value = _messages.value.map { message ->
            if (message.id == id) message.copy(status = status) else message
        }
    }

    /** Количество незавершённых сборок фото — для диагностики. */
    fun pendingImageCount(): Int = pendingImages.size

    /** Размер дедуп-множества seen — для тестов на ограничение памяти. */
    @VisibleForTesting
    internal fun trackedSeenIdCount(): Int = seen.size()

    /** Размер множества учтённых реакций — для тестов на ограничение памяти. */
    @VisibleForTesting
    internal fun trackedReactionCount(): Int = seenReactions.size()

    /**
     * Нарезка строки на кадры по лимиту байт.
     *
     * Кадр ограничен байтами, а не символами: `Ф` в UTF-8 — 2 байта, и
     * посимвольная нарезка (или `chunked`) дала бы кадр больше лимита.
     * Идём по code point'ам и считаем байты без аллокаций на символ —
     * старая версия делала `toString().toByteArray()` на каждый символ
     * и на 2 МБ текста вызывала jank/ANR на главном потоке.
     */
    private fun splitByUtf8Bytes(value: String, maxBytes: Int): List<String> {
        if (value.isEmpty()) return emptyList()
        val parts = mutableListOf<String>()
        var start = 0
        var used = 0
        var index = 0
        while (index < value.length) {
            val codePoint = value.codePointAt(index)
            val charCount = Character.charCount(codePoint)
            val size = when {
                codePoint < 0x80 -> 1
                codePoint < 0x800 -> 2
                codePoint < 0x1_0000 -> 3
                else -> 4
            }
            if (used + size > maxBytes && index > start) {
                parts += value.substring(start, index)
                start = index
                used = 0
            }
            used += size
            index += charCount
        }
        if (start < value.length) parts += value.substring(start)
        return parts
    }

    /** В истории держим только последние фото, иначе файл растёт до десятков МБ. */
    private fun compactImages(messages: List<ChatMessage>): List<ChatMessage> {
        var kept = 0
        return messages.asReversed().map { message ->
            if (message.imageBase64 == null) {
                message
            } else {
                kept++
                if (kept <= MAX_STORED_IMAGES) message else message.copy(imageBase64 = null)
            }
        }.asReversed()
    }

    companion object {
        const val MAX_TEXT_CHARS = 4_096

        private const val MAX_WIRE_TEXT_CHARS = 8_192
        private const val MAX_ID_CHARS = 128
        private const val MAX_STORED = 200
        private const val MAX_IN_MEMORY = 1_000

        /**
         * Лимит дедуп-множеств (seen / seenReactions / receivedThisSession).
         *
         * В 4 раза больше MAX_IN_MEMORY: дедуп должен покрывать всё, что
         * реально лежит в `_messages` (≤1000), с запасом на вытеснение из
         * списка сообщений. Ключ реакции включает отправителя и id, поэтому
         * при 1000 видимых сообщениях лимит реакций может исчерпаться раньше —
         * повтор старой реакции после вытеснения снова накрутит счётчик;
         * защита от бесконечного роста важнее точности старых реакций.
         * Старые id за лимитом при повторной доставке не создают дубликат:
         * `onIncoming` проверяет `_messages` по id (см. `fresh`).
         */
        private const val MAX_TRACKED_IDS = 4_096

        /**
         * Бюджет base64-картинок в памяти (≈24 МБ текста). Старые вытесняются
         * первыми; на диске действует отдельный лимит MAX_STORED_IMAGES.
         */
        private const val MAX_IN_MEMORY_IMAGE_CHARS = 32_000_000
        private const val IMAGE_TRANSFER_TIMEOUT_MS = 120_000L
        const val MAX_STORED_IMAGES = 10
        const val PERSIST_DEBOUNCE_MS = 3_000L
        const val IMAGE_CHUNK_BYTES = 40_000
        const val MAX_IMAGE_CHUNKS = 64
        const val MAX_PENDING_IMAGES = 8
        const val MAX_IMAGE_BASE64 = 2_000_000
        const val TYPING_SEND_INTERVAL_MS = 2_000L
        const val TYPING_STOP_MS = 3_000L
        const val TYPING_EXPIRE_MS = 4_000L
    }
}
