package dev.trainchat.chat

import dev.trainchat.util.bestEffort
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * Владелец состояния комнаты и поколений истории.
 *
 * Дисковые операции, их мьютекс, номер поколения и флаги загрузки живут здесь;
 * [ChatRepository] отвечает за сообщения в памяти и отдаёт сюда колбэки
 * [Host]. Порядок «сохранить старую комнату → сменить поколение → очистить
 * память → загрузить новую» сохраняется целиком внутри этого класса.
 */
@OptIn(FlowPreview::class)
internal class HistoryPersistence(
    private val store: MessageStore?,
    private val scope: CoroutineScope,
    private val messages: StateFlow<List<ChatMessage>>,
    private val storageDispatcher: CoroutineDispatcher,
    private val isConnected: () -> Boolean,
    private val expectedRoom: (() -> String?)?,
    private val persistDebounceMs: Long,
    private val host: Host,
) {
    /** Мост к памяти чата: сообщения, бейджи и дедуп-множества живут в репозитории. */
    internal interface Host {
        /** Комната сменилась: привязать подписи к ней и очистить состояние памяти. */
        fun onRoomSwitched(room: String)

        /** Слить загруженные сообщения с пришедшими за время чтения; вернуть итог. */
        fun onHistoryLoaded(loaded: List<ChatMessage>): List<ChatMessage>

        /** Чтение не удалось: запись запрещена до следующей смены комнаты. */
        fun onLoadError(room: String)

        /** Очистка истории: сбросить сообщения, бейджи, печать и дедуп. */
        fun onHistoryCleared()

        /** Очистить память, только если в ней всё ещё ровно [snapshot]. */
        fun clearMessagesIf(snapshot: List<ChatMessage>): Boolean
    }

    private val _issue = MutableStateFlow<HistoryIssue?>(null)
    val issue: StateFlow<HistoryIssue?> = _issue.asStateFlow()

    private val _room = MutableStateFlow<String?>(null)
    val room: StateFlow<String?> = _room.asStateFlow()
    private val roomId: String? get() = _room.value

    /** Файл истории трогаем строго последовательно: load / save / clear. */
    val mutex = Mutex()

    /** Переключения комнаты сериализованы: у функции есть точки приостановки. */
    private val switchMutex = Mutex()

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

    /**
     * Пока идёт загрузка истории новой комнаты, не пишем в файл: иначе
     * очистка при переключении успела бы затереть историю раньше загрузки.
     */
    @Volatile
    private var suppressPersist = false

    /** Поколение истории: очистка/смена комнаты отменяет устаревшую загрузку. */
    @Volatile
    var generation = 0
        private set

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
        store?.let { messageStore ->
            persistJob = scope.launch(storageDispatcher) {
                messages
                    .debounce(persistDebounceMs)
                    .collect { snapshot ->
                        // Без комнаты сохранять некуда: история не должна
                        // всплывать в следующей комнате.
                        val room = roomId ?: return@collect
                        if (!mayPersistHistory()) return@collect
                        // Файл принадлежит комнате только после успешной
                        // активации. Для уже активной комнаты писать можно
                        // и во время перезагрузки истории (roomLoaded=false).
                        if (!roomLoaded && !roomActive) return@collect
                        val generation = generation

                        // A7: пустой снапшот может прийти из switchRoom —
                        // это очистка состояния, а не удаление истории.
                        // history.enc хранит историю только одной комнаты,
                        // поэтому writable только если файл уже принадлежит
                        // этой комнате. Иначе пишем поверх чужой истории.
                        if (snapshot.isEmpty()) {
                            val outcome = mutex.withLock { read(messageStore, room) }
                            if (outcome !is HistoryLoad.Loaded) return@collect
                        }

                        // Сначала завершаем очистку диска: иначе она может
                        // выполниться после этой записи и стереть историю.
                        storeClearJob?.join()
                        bestEffort {
                            mutex.withLock {
                                // Пока снапшот ждал debounce, комнату могли
                                // сменить, а историю — очистить: чужое или
                                // устаревшее состояние под новым id не пишем.
                                if (generation != this@HistoryPersistence.generation) return@withLock
                                if (roomId != room || !mayPersistHistory()) return@withLock
                                if (snapshot != messages.value) return@withLock
                                persistSnapshot(messageStore, room, snapshot)
                            }
                        }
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
            if (room.isEmpty()) return@withLock
            if (room == roomId) {
                _issue.compareAndSet(HistoryIssue.Switch, HistoryIssue.Save)
                return@withLock
            }

            loadJob?.join()
            val previousGeneration = generation
            val wasSuppressed = suppressPersist
            if (store != null) suppressPersist = true
            try {
                storeClearJob?.join()
                if (_issue.value == HistoryIssue.Clear) return@withLock
                val oldRoom = roomId
                if (store != null && oldRoom != null && hasActiveHistory()) {
                    if (!saveBeforeSwitch(store, oldRoom)) {
                        if (_issue.value != HistoryIssue.Clear) _issue.value = HistoryIssue.Switch
                        return@withLock
                    }
                }
            } finally {
                if (generation == previousGeneration) suppressPersist = wasSuppressed
            }

            generation += 1
            suppressPersist = store != null
            roomLoaded = false
            roomActive = false
            loadFailed = false
            loadJob?.cancel()
            loadJob = null
            // Подписи привязаны к комнате: транспорт проверяет их тем же id.
            // Комнату меняем после очистки памяти, как и раньше, чтобы
            // параллельная отправка не подписывалась новым id под старую сессию.
            host.onRoomSwitched(room)
            _room.value = room
            _issue.value = null

            // Комната уже в Connected, а повторного события status может не
            // быть. Не загружаем историю «в пустоту» — только при связи.
            if (isConnected()) activateRoom()
        }
    }

    private suspend fun saveBeforeSwitch(store: MessageStore, room: String): Boolean {
        while (true) {
            currentCoroutineContext().ensureActive()
            storeClearJob?.join()
            if (_issue.value == HistoryIssue.Clear) return false
            val generation = generation
            val snapshot = messages.value
            if (snapshot.isEmpty()) return true
            val saved = withContext(storageDispatcher) {
                mutex.withLock {
                    if (generation != this@HistoryPersistence.generation) return@withLock true
                    save(store, room, snapshot)
                }
            }
            if (generation != this@HistoryPersistence.generation) continue
            if (!saved) return false
            if (host.clearMessagesIf(snapshot)) return true
        }
    }

    private fun hasActiveHistory(): Boolean = (roomLoaded || roomActive) && !loadFailed

    private fun mayPersistHistory(): Boolean = !suppressPersist &&
        !loadFailed &&
        _issue.value != HistoryIssue.Clear

    /** Готовность принимать сообщения: смена комнаты или чужой id блокируют чат. */
    fun isReady(room: String? = roomId): Boolean {
        val expected = expectedRoom
        if (room == null && expected != null) return false
        return _issue.value != HistoryIssue.Switch && (expected == null || expected() == room)
    }

    private fun persistSnapshot(store: MessageStore, room: String, snapshot: List<ChatMessage>) {
        if (save(store, room, snapshot)) {
            _issue.compareAndSet(HistoryIssue.Save, null)
        } else {
            _issue.compareAndSet(null, HistoryIssue.Save)
        }
    }

    /**
     * Комната установила соединение — теперь можно прочитать её историю.
     * Вызывается из AppGraph при `ConnectionStatus.Connected`.
     */
    fun activateRoom() {
        val messageStore = store ?: return
        val room = roomId ?: return
        if (roomLoaded || !isReady() || _issue.value == HistoryIssue.Clear) return
        // Загрузка началась — комната считается активной: сообщения,
        // пришедшие во время чтения файла, можно сохранять.
        roomActive = true
        suppressPersist = true

        val generation = generation
        loadJob?.cancel()
        loadJob = scope.launch(storageDispatcher) {
            // Сначала завершаем очистку: иначе чтение вернёт только что
            // удалённую историю (поколение при этом ещё не менялось).
            storeClearJob?.join()
            val outcome = mutex.withLock { read(messageStore, room) }

            var loaded: List<ChatMessage> = emptyList()
            val merged = withContext(Dispatchers.Main.immediate) {
                // Пока шла загрузка, комнату могли сменить или очистить.
                if (generation != this@HistoryPersistence.generation || roomId != room) return@withContext null
                if (outcome is HistoryLoad.Error || outcome is HistoryLoad.Unsupported) {
                    // Файл битый/ключ отозван: не перезаписываем его,
                    // либо создан новой версией приложения. Запрещаем запись
                    // до явной очистки или смены комнаты.
                    loadFailed = true
                    _issue.value = HistoryIssue.Read
                    roomActive = false
                    suppressPersist = false
                    host.onLoadError(room)
                    return@withContext null
                }
                loaded = (outcome as? HistoryLoad.Loaded)?.messages.orEmpty()
                // Сообщения, пришедшие за время загрузки, не теряем.
                // update(), а не чтение + присваивание: send() может добавить
                // сообщение между этими шагами на другом потоке, и простое
                // присваивание затёрло бы его пустым снапшотом.
                val all = host.onHistoryLoaded(loaded)
                roomLoaded = true
                loadFailed = false
                _issue.compareAndSet(HistoryIssue.Read, null)
                if (outcome is HistoryLoad.Loaded && outcome.migrationPending) {
                    _issue.compareAndSet(null, HistoryIssue.Save)
                }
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
                mutex.withLock {
                    if (generation != this@HistoryPersistence.generation || roomId != room || !mayPersistHistory()) {
                        return@withLock
                    }
                    if (merged != messages.value) return@withLock
                    persistSnapshot(messageStore, room, merged)
                }
            }
        }
    }

    /** Немедленно сбросить историю на диск, не дожидаясь debounce. */
    fun requestFlush() {
        val messageStore = store ?: return
        val room = roomId ?: return
        val snapshot = messages.value
        if (snapshot.isEmpty()) return
        if (!hasActiveHistory()) return
        val generation = generation
        scope.launch(storageDispatcher) {
            withContext(NonCancellable) {
                // Сначала дожидаемся удаления файла: запись не должна
                // проиграть гонку очистке, поставленной раньше.
                storeClearJob?.join()
                bestEffort {
                    mutex.withLock {
                        if (generation != this@HistoryPersistence.generation) return@withLock
                        if (roomId != room || !mayPersistHistory()) return@withLock
                        // Пока ждали лок, могло прийти новое сообщение: старый
                        // снапшот не должен затереть более свежий (его запишет
                        // следующий debounce).
                        if (snapshot != messages.value) return@withLock
                        persistSnapshot(messageStore, room, snapshot)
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
        if (messages.value.isEmpty() && _issue.value != HistoryIssue.Save) return
        if (!hasActiveHistory()) return
        withContext(storageDispatcher + NonCancellable) {
            // Очистка диска, запущенная раньше, должна завершиться до новой
            // записи: иначе она сотрёт только что сохранённые сообщения.
            // join — внутри NonCancellable: отмена вызывающего не должна
            // оставить «полузаписанное» состояние.
            storeClearJob?.join()
            // Поколение и снапшот читаем после join: clear() между ними
            // иначе пропустил бы снапшот «до очистки» на диск.
            val generation = generation
            val snapshot = messages.value
            if (snapshot.isEmpty() && _issue.value != HistoryIssue.Save) return@withContext
            mutex.withLock {
                if (generation != this@HistoryPersistence.generation) return@withLock
                if (roomId != room || !mayPersistHistory()) return@withLock
                // Пока ждали лок, могло прийти новое сообщение: старый
                // снапшот не должен затереть более свежий.
                if (snapshot != messages.value) return@withLock
                persistSnapshot(messageStore, room, snapshot)
            }
        }
    }

    /** Полная очистка истории (файл на диске тоже). */
    fun clear() {
        // Устаревшая загрузка, начатая до очистки, не должна вернуть историю.
        generation += 1
        loadJob?.cancel()
        loadJob = null
        suppressPersist = false
        loadFailed = false
        roomLoaded = false
        // Файл удалён, но комната остаётся активной: иначе после «Очистить
        // историю» при живом соединении новые сообщения жили бы только
        // в памяти (повторного Connected не будет, activateRoom не позовут).
        roomActive = isConnected()
        val generation = generation
        host.onHistoryCleared()
        scheduleClear(generation)
    }

    suspend fun retryClear() {
        if (_issue.value != HistoryIssue.Clear) return
        scheduleClear(generation)
        storeClearJob?.join()
        requestFlush()
    }

    private fun scheduleClear(generation: Int) {
        storeClearJob = store?.let { messageStore ->
            scope.launch(storageDispatcher) {
                bestEffort {
                    mutex.withLock {
                        // Запись, поставленная в очередь до очистки, не должна
                        // воскресить историю после удаления файла.
                        if (generation != this@HistoryPersistence.generation) return@withLock
                        val cleared = clearStore(messageStore)
                        if (generation == this@HistoryPersistence.generation) {
                            _issue.value = if (cleared) null else HistoryIssue.Clear
                        }
                    }
                }
            }
        }
    }

    /** Остановить фоновые задачи; последние сообщения при этом фиксируются. */
    fun close() {
        // B: сначала фиксируем последние сообщения, потом отменяем задачи.
        requestFlush()
        persistJob?.cancel()
        loadJob?.cancel()
        persistJob = null
        loadJob = null
        // Отменённая загрузка не успеет снять флаги; без сброса повторный
        // start() навсегда перестал бы сохранять историю.
        suppressPersist = false
        loadFailed = false
        roomActive = false
    }

    fun read(store: MessageStore, room: String): HistoryLoad = try {
        store.loadOutcome(room)
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        HistoryLoad.Error
    }

    fun save(store: MessageStore, room: String, snapshot: List<ChatMessage>): Boolean = try {
        store.save(room, compactImages(snapshot.takeLast(MAX_STORED)))
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        false
    }

    fun clearStore(store: MessageStore): Boolean = try {
        store.clear()
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        false
    }

    private companion object {
        const val MAX_STORED = 200
    }
}
