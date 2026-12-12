package dev.trainchat.di

import android.content.Context
import android.os.Build
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import dev.trainchat.chat.ChatRepository
import dev.trainchat.chat.ChatSessionBoundary
import dev.trainchat.crypto.PairingPayload
import dev.trainchat.crypto.RoomId
import dev.trainchat.chat.SwitchableTransport
import dev.trainchat.connect.ConnectionManager
import dev.trainchat.connect.ConnectionStatus
import dev.trainchat.data.EncryptedMessageStore
import dev.trainchat.data.RoomHistoryRepository
import dev.trainchat.diag.DiagnosticsLog
import dev.trainchat.data.SettingsStore
import dev.trainchat.media.MediaLibraryStore
import dev.trainchat.media.MediaProbe
import dev.trainchat.media.PlaybackController
import dev.trainchat.media.MovieLibrary
import dev.trainchat.media.MovieProbeTokens
import dev.trainchat.media.MovieSelectionResolver
import dev.trainchat.media.RemoteControlGuard
import dev.trainchat.media.ShaProbeGuard
import dev.trainchat.notify.ChatNotificationCoordinator
import dev.trainchat.service.ChatSyncService
import dev.trainchat.sync.SyncEngine
import dev.trainchat.proto.MediaInfo
import dev.trainchat.proto.MediaUpdate
import dev.trainchat.proto.PlaybackAction
import dev.trainchat.util.bestEffort
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Ручная сборка зависимостей — пока без Hilt.
 *
 * Здесь живут: репозиторий чата, сменный транспорт, менеджер соединения
 * и координатор уведомлений. Всё создаётся один раз при старте приложения.
 */
object AppGraph {

    private var initialized = false

    val isInitialized: Boolean get() = initialized

    private val _openChatEvents = MutableStateFlow(0)
    val openChatEvents: StateFlow<Int> = _openChatEvents.asStateFlow()

    private lateinit var scope: CoroutineScope
    private lateinit var notifications: ChatNotificationCoordinator
    private lateinit var appContext: Context
    private var serviceStarted = false

    /**
     * Начало текущей сессии связи (локальные часы). Нужно, чтобы после
     * переподключения досылать только сообщения этой сессии, а «хвосты»
     * прошлых комнат не уходили новому собеседнику.
     */
    private var sessionStartedAtMillis = 0L

    /**
     * Токены текущих picker-probe по URI: выбор A → B и возврат к A через
     * библиотеку не должен отменять SHA A, но повторный picker A — должен.
     */
    private val pickerProbeTokens = MovieProbeTokens()

    /** URI, для которых уже идёт фоновый SHA: не запускаем второй. */
    private val shaProbes = ShaProbeGuard()

    lateinit var chat: ChatRepository
        private set

    lateinit var transport: SwitchableTransport
        private set

    lateinit var connection: ConnectionManager
        private set

    lateinit var sync: SyncEngine
        private set

    fun init(context: Context) {
        if (initialized) return
        initialized = true

        val appContext = context.applicationContext
        this.appContext = appContext
        SettingsStore.init(appContext)
        MediaLibraryStore.init(appContext)
        // Keystore + файл истории комнат читаются в IO-акторе, не на Main.
        RoomHistoryRepository.initAsync(appContext)
        // Одна упавшая корутина не должна молча уносить приложение:
        // пишем причину в диагностику, остальные задачи продолжают работу.
        val crashHandler = CoroutineExceptionHandler { _, error ->
            DiagnosticsLog.add(
                "необработанная ошибка корутины: ${error.message ?: error::class.simpleName}",
            )
        }
        scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate + crashHandler)
        val deviceName = Build.MODEL ?: "Android"
        // Стабильный id установки: без него после перезапуска собеседник
        // считал бы устройство новым и отвергал правки старых сообщений.
        val deviceId = SettingsStore.installDeviceId()

        // Возвращаем выбранный фильм после перезапуска, но только если доступ
        // к файлу реально сохранился (не все файловые менеджеры дают persistable URI).
        SettingsStore.movieUri?.let { raw ->
            runCatching { android.net.Uri.parse(raw) }.getOrNull()?.let { uri ->
                // scope — Main.immediate: проверки и записи не гоняются
                // с выбором пользователя и со сканированием библиотеки.
                scope.launch {
                    val readable = withContext(Dispatchers.IO) {
                        runCatching {
                            appContext.contentResolver.openFileDescriptor(uri, "r")?.use { true } ?: false
                        }.getOrDefault(false)
                    }

                    if (!readable) {
                        // Не затираем выбор, сделанный пользователем за это время.
                        if (SettingsStore.movieUri == raw) {
                            SettingsStore.movieUri = null
                            // B: имя без URI — «висячая» карточка фильма,
                            // который больше нельзя открыть.
                            SettingsStore.movieName = null
                        }
                        return@launch
                    }
                    // Пока шла проверка, пользователь мог открыть другой фильм —
                    // восстановление не должно вклиниться.
                    if (MovieLibrary.uri.value != null || SettingsStore.movieUri != raw) return@launch

                    val name = SettingsStore.movieName
                    MovieLibrary.select(uri = uri, name = name)
                    val generation = MovieLibrary.generation.value
                    // Индикатор здесь не ставим: восстановление идёт на старте,
                    // а более новый picker того же URI не должен его потерять.
                    // Хеш из библиотеки переживает перезапуск: подставляем его,
                    // чтобы не «терять» SHA до нового probe.
                    val storedSha = MediaLibraryStore.movies.value
                        .firstOrNull { it.uri == uri.toString() }?.sha256
                    val probed = withContext(Dispatchers.IO) {
                        runCatching { MediaProbe.probe(appContext, uri, name) }.getOrNull()
                    }
                    val info = when {
                        probed == null -> null
                        probed.sha256 == null && storedSha != null -> probed.copy(sha256 = storedSha)
                        else -> probed
                    }
                    // Пользователь мог выбрать другой фильм, пока шёл probe:
                    // info старого файла не должен лечь к новому URI.
                    if (MovieLibrary.generation.value != generation) return@launch
                    if (MovieLibrary.uri.value != uri || SettingsStore.movieUri != raw) return@launch
                    // Имя могло не сохраниться (выбор прервали до запроса):
                    // берём его из ContentResolver и запоминаем.
                    val resolved = name ?: info?.name
                    if (name == null && resolved != null) SettingsStore.movieName = resolved
                    MovieLibrary.update(name = resolved, info = info)
                    MediaLibraryStore.upsertInfo(uri, resolved, info)
                    if (info?.sha256 == null) {
                        // Хеша нет (процесс убили во время SHA): досчитываем
                        // в фоне, не задерживая восстановление имени и не
                        // трогая индикатор более нового выбора. Picker того же
                        // URI уже считает SHA — второй расчёт не нужен.
                        val key = uri.toString()
                        if (!pickerProbeTokens.isActive(key) && shaProbes.tryStart(key)) {
                            try {
                                val sha = withContext(Dispatchers.IO) {
                                    runCatching { MediaProbe.sha256(appContext, uri) }.getOrNull()
                                }
                                if (sha != null) {
                                    // SHA сохраняем в библиотеку всегда, даже если
                                    // уже выбран другой фильм: вернувшись к этому
                                    // URI через библиотеку, пользователь получит
                                    // хеш из записи. Имя не передаём — upsertInfo
                                    // сохранит существующее.
                                    MediaLibraryStore.upsertInfo(uri, null, MediaInfo(sha256 = sha))
                                    if (MovieLibrary.uri.value == uri &&
                                        SettingsStore.movieUri == raw
                                    ) {
                                        val current = MovieLibrary.info.value ?: MediaInfo()
                                        MovieLibrary.setInfo(current.copy(sha256 = sha))
                                    }
                                }
                            } finally {
                                shaProbes.finish(key)
                            }
                        }
                    }
                }
            }
        }

        transport = SwitchableTransport(scope)
        transport.configureLocal(deviceId, deviceName)
        chat = ChatRepository(
            transport = transport,
            scope = scope,
            store = EncryptedMessageStore(appContext),
            localId = deviceId,
            localName = deviceName,
            isConnected = {
                ::connection.isInitialized && connection.status.value == ConnectionStatus.Connected
            },
        )
        chat.start()

        connection = ConnectionManager(
            context = appContext,
            scope = scope,
            deviceName = deviceName,
            localDeviceId = deviceId,
            transport = transport,
            localMedia = { MovieLibrary.info.value },
            requireApproval = true,
        )

        // История чата привязана к комнате: как только появляется QR
        // (хост) или гость входит по нему, комната становится текущей,
        // и чужая история из прошлого раза не показывается.
        scope.launch {
            connection.lastPayload.collect { payload ->
                val roomId = payload?.let { runCatching { RoomId.of(it) }.getOrNull() }
                if (roomId != null) chat.switchRoom(roomId)
            }
        }

        sync = SyncEngine(
            transport = transport,
            scope = scope,
            isHost = { connection.isHost },
            audioOffsetMs = { SettingsStore.audioOffsetMs },
            powerSaving = { SettingsStore.powerSaving },
            playbackActiveProvider = { playbackIntent(PlaybackController.peek()) },
        )
        // Позднее подключение: пока не пришёл первый Pong, смещение часов
        // неизвестно и якорь идущего хоста не превращается в позицию. Сразу
        // пересчитываем после первого Pong, не дожидаясь следующего якоря —
        // иначе при экономии энергии гость до 8 с играет с начала. Держим
        // это на уровне приложения, а не в экране плеера: воспроизведение
        // могли запустить из шторки или другого экрана.
        scope.launch {
            sync.pongCount.collect {
                PlaybackController.peek()?.let { player ->
                    if (player.currentMediaItem != null) applyRemoteState(player)
                }
            }
        }
        startSyncLoop()

        // Команды гостя: хост применяет у себя и сразу шлёт авторитетный якорь.
        scope.launch {
            sync.commands.collect { command ->
                val player = PlaybackController.peek() ?: return@collect
                RemoteControlGuard.markRemoteChange(command.positionMs)

                try {
                    when (command.action) {
                        PlaybackAction.PLAY -> player.play()
                        PlaybackAction.PAUSE -> player.pause()
                        PlaybackAction.SEEK -> player.seekTo(command.positionMs)
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    DiagnosticsLog.add(
                        "хост: команда ${command.action} не применена: ${error.message}",
                    )
                }

                if (command.action == PlaybackAction.SEEK) {
                    DiagnosticsLog.add("хост: команда SEEK → ${command.positionMs} мс")
                }

                bestEffort {
                    sync.publish(
                        positionMs = when (command.action) {
                            // seekTo асинхронно: currentPosition может быть ещё старым.
                            PlaybackAction.SEEK -> command.positionMs
                            else -> player.currentPosition
                        },
                        playing = playbackIntent(player),
                    )
                }
            }
        }

        notifications = ChatNotificationCoordinator(
            context = appContext,
            repository = chat,
            scope = scope,
            peerName = { connection.peer.value?.name },
        )
        notifications.start()

        // Смена фильма должна сразу обновлять данные у собеседника: иначе
        // предупреждение «Файлы отличаются» остаётся от старого выбора.
        scope.launch {
            MovieLibrary.info.collect { info ->
                if (connection.status.value == ConnectionStatus.Connected) {
                    bestEffort { transport.send(MediaUpdate(media = info)) }
                }
            }
        }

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
                        chat.activateRoom()
                        startService(connection.peer.value?.name)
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
                        val since = sessionStartedAtMillis
                        scope.launch { chat.retryFailed(sinceMillis = since) }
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
                        startService(null)
                        sync.stop()
                    }
                }
            }
        }
    }

    private fun startService(peerName: String?) {
        // На Android 12+ запуск FGS из фона может быть запрещён системой.
        // Это не должно убивать подписку на статусы и синхронизацию.
        runCatching {
            if (!serviceStarted) {
                ChatSyncService.start(appContext, peerName)
                serviceStarted = true
            } else if (peerName != null) {
                ChatSyncService.start(appContext, peerName)
            }
        }.onFailure {
            DiagnosticsLog.add("сервис: запуск отклонён системой: ${it.message}")
        }
    }

    private fun stopService() {
        if (serviceStarted) {
            runCatching { ChatSyncService.stop(appContext) }
            serviceStarted = false
        }
    }

    /**
     * Единая точка применения якоря гостем: вызывается и из плеера (сразу
     * при получении якоря), и из фонового цикла. Обе ветки используют одну
     * логику, поэтому повторной/противоречивой перемотки не возникает.
     */
    suspend fun applyRemoteState(player: ExoPlayer) {
        if (connection.isHost || sync.backgroundPaused || !sync.anchorIsFresh()) return
        val anchor = sync.remoteAnchor.value ?: return

        bestEffort {
            if (anchor.playing && !player.isPlaying) {
                // play() нельзя откладывать до выяснения цели: он включает
                // пинги гостя (playbackActive), а первый Pong даёт смещение
                // часов, без которого якорь идущего хоста не превратить в
                // позицию. Иначе поздний гость снова ждёт следующий якорь.
                RemoteControlGuard.markRemoteChange(player.currentPosition)
                player.play()
            }
            if (!anchor.playing && player.isPlaying) {
                RemoteControlGuard.markRemoteChange(player.currentPosition)
                player.pause()
            }

            when (val correction = sync.correctionFor(player.currentPosition)) {
                null -> {
                    // Скорость возвращаем только когда ошибки действительно нет.
                    // Иначе «null» означает «нет свежего якоря/смещения», и
                    // сброс скорости ломал начатую коррекцию.
                    val error = sync.errorMsFor(player.currentPosition)
                    if (error != null && kotlin.math.abs(error) < SPEED_RESET_DEAD_ZONE_MS &&
                        player.playbackParameters.speed != 1f
                    ) {
                        player.setPlaybackSpeed(1f)
                    }
                }

                else -> correction.seekToMs?.let { target ->
                    // Якорь, из которого посчитан target, уже отыгран —
                    // пока не придёт следующий, повторно не корректируем.
                    val duration = player.duration
                    val safeTarget = if (duration > 0) target.coerceIn(0L, duration) else target
                    sync.noteLocalChange()
                    RemoteControlGuard.markRemoteChange(safeTarget)
                    DiagnosticsLog.add("гость: подгонка позиции → $safeTarget мс")
                    player.seekTo(safeTarget)
                } ?: correction.speed?.let { speed ->
                    // Скорость не порождает событий play/pause/seek — эха не будет.
                    player.setPlaybackSpeed(speed.toFloat())
                }
            }
        }
    }

    /**
     * Намерение играть, а не «кадры прямо сейчас идут»: при буферизации
     * `isPlaying == false`, хотя пользователь паузу не нажимал.
     */
    private fun playbackIntent(player: ExoPlayer?): Boolean =
        player != null &&
            player.currentMediaItem != null &&
            player.playWhenReady &&
            player.playbackState != Player.STATE_ENDED

    /**
     * Периодическая синхронизация на уровне приложения: продолжает работать,
     * когда хост или гость ушли из плеера в чат.
     */
    private fun startSyncLoop() {
        scope.launch {
            while (true) {
                // Пока комнаты нет — вообще не просыпаемся.
                connection.status.first { it == ConnectionStatus.Connected }

                while (connection.status.value == ConnectionStatus.Connected) {
                    val player = PlaybackController.peek()
                    sync.setPlaybackActive(playbackIntent(player))

                    if (player == null || player.currentMediaItem == null) {
                        // Без фильма синхронизировать нечего; не будим устройство
                        // каждые 2 с — плеер сам сообщит, когда начнёт играть.
                        delay(10_000L)
                        continue
                    }

                    if (connection.isHost) {
                        bestEffort {
                            sync.publish(
                                positionMs = player.currentPosition,
                                playing = playbackIntent(player),
                            )
                        }
                    } else {
                        applyRemoteState(player)
                    }

                    val saving = SettingsStore.powerSaving
                    delay(
                        when {
                            player.isPlaying && saving -> 8_000L
                            player.isPlaying -> 1_000L
                            // На паузе состояние почти не меняется — можно реже.
                            saving -> 30_000L
                            else -> 5_000L
                        },
                    )
                }
            }
        }
    }

    /** Запрос «открыть чат» из уведомления. */
    fun requestOpenChat() {
        if (!initialized) return
        _openChatEvents.value += 1
    }

    /**
     * Досчитать SHA-256 для фильма, выбранного из библиотеки, если хеша нет
     * (старая запись, прерванный probe, сбой чтения в прошлой сессии).
     * Имя и метаданные не трогаем — только хеш.
     */
    fun ensureMovieSha(uri: android.net.Uri) {
        if (!initialized) return
        val key = uri.toString()
        // Только для записей библиотеки: SHA без имени создал бы в библиотеке
        // безымянную запись.
        if (MediaLibraryStore.movies.value.none { it.uri == key }) return
        // Picker-probe того же файла уже считает SHA, да и повторный тап по
        // записи не должен запускать второй полный расчёт.
        if (pickerProbeTokens.isActive(key)) return
        scope.launch {
            // tryStart внутри корутины: отменённый scope не оставит URI
            // навсегда в guard.
            if (!shaProbes.tryStart(key)) return@launch
            try {
                val sha = withContext(Dispatchers.IO) {
                    runCatching { MediaProbe.sha256(appContext, uri) }.getOrNull()
                } ?: return@launch
                MediaLibraryStore.upsertInfo(uri, null, MediaInfo(sha256 = sha))
                if (MovieLibrary.uri.value == uri) {
                    val current = MovieLibrary.info.value ?: MediaInfo()
                    MovieLibrary.setInfo(current.copy(sha256 = sha))
                }
            } finally {
                shaProbes.finish(key)
            }
        }
    }

    /**
     * Выбор фильма через системный picker.
     *
     * Две фазы: сначала быстрые метаданные — имя сразу уходит в UI, настройки
     * и библиотеку; затем отдельно SHA-256. Так большой/облачный файл не
     * держит заглушку до конца хеширования, но хеш всё равно считается
     * (от него зависят выбор фильма по хешу и проверка расхождения файлов).
     * Резолв идёт в app-scope: уход с экрана не отменяет имя/параметры.
     */
    fun selectPickedMovie(uri: android.net.Uri) {
        if (!initialized) return
        val key = uri.toString()
        val token = pickerProbeTokens.next(key)
        // Выбор фиксируем сразу: пользователь мог закрыть экран.
        MovieLibrary.select(uri = uri, name = null, info = null)
        // Имя прежнего файла не гасим, пока выбор не сменился: повторный
        // picker того же URI с неудачным probe не должен показывать заглушку
        // вместо уже известного имени.
        if (dev.trainchat.data.shouldClearMovieName(SettingsStore.movieUri, key)) {
            SettingsStore.movieName = null
        }
        SettingsStore.movieUri = key
        MovieLibrary.setProbing(true)

        // scope — Main.immediate: публикация и записи в store идут на Main,
        // поэтому не гоняются с другими выборами и сканированием библиотеки.
        scope.launch {
            try {
                withContext(Dispatchers.IO) {
                    runCatching {
                        appContext.contentResolver.takePersistableUriPermission(
                            uri,
                            android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION,
                        )
                    }
                }

                val resolver = MovieSelectionResolver(
                    probeMetadata = { u, n -> MediaProbe.probe(appContext, u, n) },
                    probeSha256 = { u ->
                        // ensureMovieSha/restore уже считает SHA этого файла —
                        // второй полный проход по большому/облачному файлу не нужен.
                        if (shaProbes.isActive(u.toString())) {
                            null
                        } else {
                            MediaProbe.sha256(appContext, u)
                        }
                    },
                )
                val info = try {
                    resolver.resolve(uri, null) { metadata ->
                        if (!pickerProbeTokens.isCurrent(key, token)) return@resolve false
                        if (MovieLibrary.uri.value != uri || SettingsStore.movieUri != uri.toString()) {
                            return@resolve false
                        }
                        // Имя не подставляем заглушкой: при неудачном probe пусть
                        // восстановление при следующем старте перезапросит его.
                        val name = metadata?.name
                        if (name != null) SettingsStore.movieName = name
                        // update, а не select: выбор уже зафиксирован в начале.
                        MovieLibrary.update(name = name, info = metadata)
                        MediaLibraryStore.upsertInfo(uri, name, metadata)
                        true
                    }
                } finally {
                    // Индикатор гасим только у актуального picker-probe: старая
                    // корутина не должна скрыть «Проверяем файл…» у нового выбора.
                    if (pickerProbeTokens.isCurrent(key, token) && MovieLibrary.uri.value == uri) {
                        MovieLibrary.setProbing(false)
                    }
                }

                // Повторный picker того же URI делает этот результат устаревшим.
                if (!pickerProbeTokens.isCurrent(key, token)) return@launch
                // Хеш сохраняем в библиотеку для этого URI, даже если сейчас
                // выбран другой фильм: вернувшись к A позже, пользователь
                // получит готовый SHA, а не запись без хеша. Метаданные без
                // хеша для невыбранного URI не добавляем — иначе фильм попадёт
                // в библиотеку без SHA и без запущенного probe.
                if (info?.sha256 != null) MediaLibraryStore.upsertInfo(uri, info.name, info)
                if (MovieLibrary.uri.value != uri || SettingsStore.movieUri != uri.toString()) {
                    return@launch
                }
                // SHA мог успеть досчитать ensureMovieSha/restore, пока шёл
                // metadata-probe: не затираем его null-хешем.
                val storedSha = MediaLibraryStore.movies.value
                    .firstOrNull { it.uri == key }?.sha256
                MovieLibrary.setInfo(
                    if (info?.sha256 == null && storedSha != null) {
                        info?.copy(sha256 = storedSha)
                    } else {
                        info
                    },
                )
                // null-имя не затирает уже известное имя записи в библиотеке.
                MediaLibraryStore.upsertInfo(uri, MovieLibrary.name.value, info)
            } finally {
                pickerProbeTokens.finish(key, token)
                // SHA picker не получился (или был пропущен из-за guard), но
                // файл уже в библиотеке: досчитываем, чтобы выбор из библиотеки
                // не остался без хеша. ensureMovieSha сам проверит запись.
                if (MovieLibrary.uri.value == uri && SettingsStore.movieUri == key &&
                    MovieLibrary.info.value?.sha256 == null
                ) {
                    ensureMovieSha(uri)
                }
            }
        }
    }

    /**
     * Отключение по кнопке в постоянном уведомлении. closeRoom отправляет
     * собеседнику Bye, поэтому сессия завершается у обеих сторон.
     */
    fun disconnectFromNotification() {
        if (!initialized) return
        DiagnosticsLog.add("уведомление: отключение из шторки")
        connection.closeRoom()
    }

    /** Быстрый ответ из уведомления. */
    fun sendFromNotification(text: String, onResult: (Boolean) -> Unit = {}) {
        if (!initialized) {
            onResult(false)
            return
        }
        scope.launch {
            // goAsync() у получателя живёт 10 секунд — не держим дольше.
            // Отправку не отменяем: отмена посреди записи кадра могла бы
            // сдвинуть счётчик шифрования и порвать канал. Ждём только
            // результат, а сама отправка доживает в фоне.
            val sending = scope.async { chat.send(text) }
            val sent = kotlinx.coroutines.withTimeoutOrNull(8_000L) {
                runCatching { sending.await() }.getOrNull()
            }
            onResult(sent != null && sent.status != dev.trainchat.chat.MessageStatus.Failed)
        }
    }

    fun setAppVisible(visible: Boolean) {
        if (initialized) notifications.setAppVisible(visible)
        // Возврат в приложение — единственная надёжная точка снятия фоновой
        // паузы: экран плеера мог быть уничтожен в фоне и не прислать ON_START.
        if (visible) sync.backgroundPaused = false
        // B: при уходе в фон не ждём 3-секундного debounce — сбрасываем
        // историю на диск, иначе последние сообщения теряются при kill.
        if (!visible && initialized) chat.requestFlush()
    }

    /** Есть сохранённая комната, к которой можно вернуться после перезапуска. */
    fun hasSavedSession(): Boolean {
        if (!initialized) return false
        val saved = RoomHistoryRepository.lastSession.value ?: return false
        return saved.savedAt > 0 &&
            System.currentTimeMillis() - saved.savedAt < 24 * 60 * 60 * 1000L
    }

    /**
     * Пытается вернуться в последнюю комнату.
     * @return true — восстановлена роль ведущего, false — гостя или нечего восстанавливать.
     */
    fun restoreLastSession(): Boolean {
        if (!hasSavedSession()) return false
        val saved = RoomHistoryRepository.lastSession.value ?: return false
        val payload = runCatching { PairingPayload.decode(saved.payload) }.getOrNull()
            ?: return false
        val isHost = saved.role == "host"
        if (isHost) {
            connection.startHosting(createHotspot = payload.hasWifi, restore = payload)
        } else {
            connection.join(payload)
        }
        return isHost
    }

    private const val SPEED_RESET_DEAD_ZONE_MS = 40L
}
