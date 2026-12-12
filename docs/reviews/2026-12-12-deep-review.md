# TrainChat — глубокое техническое ревью, 12.12.2026

Статус: ревью завершено. Код не менялся; все утверждения ниже проверены
чтением файлов, `git`, локальным прогоном и GitHub Actions API.

## 0. Методика

- Прочитан весь production-код `app/src/main` (около 14 000 строк Kotlin),
  манифест, Gradle-конфигурация, ProGuard-правила, CI.
- Прочитаны все 45 файлов в `app/src/test` (44 с `@Test`), посчитаны `@Test`
  (295).
- Проверены `git status --ignored`, `git ls-files`, история всех объектов,
  ветки, теги, сообщения коммитов.
- Локально выполнен `:app:testDebugUnitTest :app:lintDebug` — 295 тестов,
  0 падений, lint без ошибок.
- Через GitHub API проверены прогоны CI: `c0f0ac6` — success,
  `c365655` (HEAD) — failure: `ConnectionManagerTest > closing a stale
  established attempt keeps the live session` завершился
  `TimeoutCancellationException`. Это похоже на флак, но природа падения
  (флак или регрессия) не доказана — H1 начинается с воспроизведения.
- Не проверялись: поведение на реальных телефонах, Play Console, реальная
  пропускная способность Wi-Fi, настройки приватного GitHub-репозитория
  (описание, topics), фактическое поведение уведомлений на заблокированном
  экране.

## 1. Краткое резюме

Проект в хорошем состоянии для стадии 2.3.3: криптоядро, протокол и
сохранение истории сделаны аккуратно, 295 unit-тестов зелёные, lint чистый,
релиз 2.3.3 собран и опубликован, секретов в истории git нет. После аудита
12.12 исправлены реальные дефекты (карантин истории, гонка QR-сканера,
неограниченные dedup-множества, валидация адресов).

Одновременно ревью нашло три вещи, которые нельзя оставлять в текущем виде:

1. **CI на HEAD красный** из-за таймаутного падения теста с реальными TCP-
   сокетами. Документальный коммит `c365655` упал, хотя не менял код.
   Природа падения не доказана; это подрывает доверие к CI и к утверждению
   «CI зелёный».
2. **Два удалённых DoS-вектора:** исчерпание 8 pre-auth слотов любым клиентом
   в LAN и раздувание `seenReactions` идентификаторами реакции до OOM.
3. **Документы расходятся с фактами:** README требует JDK 25, а CI собирает
   на 21; план говорит «Compose UI-тестов нет», хотя есть 9 Robolectric-
   Compose-тестов; план говорит «APK не в git», хотя 50-МБ APK остаётся в
   истории; в заметках 2.3.1 остались SHA коммита и серийные номера устройств.

## 2. Критические и высокие проблемы

| # | Приоритет | Файл | Проблема | Последствие |
|---|-----------|------|----------|-------------|
| 1 | **blocker (security)** | `chat/ChatRepository.kt`, `onReaction` | Нет проверки длины `messageId` и `senderId` перед добавлением ключа в `seenReactions`. Ключ `senderId|messageId|emoji` попадает в ограниченное множество (4096) до проверки, что сообщение существует. | Любой участник комнаты шлёт 4096 реакций с id по ~64 КБ → сотни мегабайт в куче → OOM процесса. PSK у участника уже есть. |
| 2 | **blocker (security)** | `connect/ConnectionManager.kt`, accept-loop | Слоты `MAX_CONCURRENT_SESSIONS=8` занимает любой TCP-клиент до аутентификации; первый кадр ждётся до 10 с, ECDH-ключи генерируются до проверки PSK. | Клиент без PSK открывает 8 соединений и переоткрывает их раз в 10 с — легальные гости получают отказ. DoS по всей LAN. |
| 3 | **high** | `.github/workflows/ci.yml`, тесты | 15 тестов используют реальные сокеты/`Dispatchers.Default`/`delay(3_500)`; большинство `ConnectionManagerTest` биндят фиксированный порт 8988. | CI нестабилен: HEAD `c365655` упал по таймауту; нужно воспроизвести и стабилизировать, иначе повторы маскируют реальные регрессии. |
| 4 | **high** | `crypto/SecureChannel.kt`, `decryptLoop` | При ошибке AEAD канал ставит `Failed`, но продолжает `collect`, молча отбрасывая кадры; `raw`/`frames` не закрываются, сессия не уведомляется. | После одного битого кадра чат становится односторонним, UI ещё до 9 с показывает «Connected», сообщения теряются без статуса. |
| 5 | **high** | `data/SettingsStore.kt`, `connect/ConnectionManager.kt` | `authToken` — install-wide bearer-секрет, не ротируется; хост отправляет свой токен каждому гостю в `Hello` до approve. | Утечка строки = вечное молчаливое одобрение на всех хостах, где токен видели; токен хоста раскрывается неподтверждённому гостю. |
| 6 | **high** | `chat/ChatRepository.kt`, отправка/приём фото | `splitByUtf8Bytes` идёт посимвольно и аллоцирует строку на символ; сборка фото `slots.joinToString` (до 2 МБ) выполняется на потоке вызывающего, часто Main. | Jank/ANR при отправке и приёме фото. |
| 7 | **high** | `data/RoomHistoryRepository.kt`, `writeLocked` | При неудачном `renameTo` — прямая `file.writeBytes(encrypted)`; в `finally` tmp удаляется. | Сбой посреди записи = потеря всей истории комнат, PSK и Wi-Fi-паролей; tmp как единственная копия не сохраняется. |
| 8 | **high (docs)** | `README.md`, `PLAN-2026-12-12.md`, `docs/releases/2.3.1.md` | README: JDK 25 при CI 21; «PRIVATE-уведомления» при канале `VISIBILITY_PUBLIC`; «20–50 Мбит/с» без замера. План: «CI зелёный», «Compose UI-тестов нет», «APK не в git». Заметки 2.3.1: SHA коммита и серийники. | Документы теряют доверие; приватность уведомлений заявлена сильнее, чем реализована; PII в релизных заметках. |

## 3. Код: архитектура и технический долг

### 3.1 Слои и зависимости

- `chat/ChatRepository.kt` зависит от `data.MessageStore`, а `data/MessageStore.kt`
  — от `chat.ChatMessage`. Пакетного цикла нет, но модель домена лежит в
  `chat`; её место — `data`/`domain`.
- `connect/ConnectionManager.kt` импортирует `chat.SwitchableTransport` и сам
  владеет транспортом чата. Соединение должно отдавать `Link`, а транспорт
  комнаты — собираться выше.
- `crypto/SecureChannel.kt` и `Handshake` используют `proto.Role`; криптографии
  не нужен enum протокола.
- UI вызывает синглтоны (`AppGraph`, `MovieLibrary`, `SettingsStore`,
  `MediaLibraryStore`) прямо из композаблов; нет ViewModel/state-holder,
  поэтому нет preview и трудно тестировать. Отсюда `!!` в `PlayerScreen`.

### 3.2 God-классы

| Класс | Строк | Что вынести |
|-------|-------|-------------|
| `ui/screens/PlayerScreen.kt` | 1110 | `PlaybackSyncController`, `PlayerNotificationController`, `ChatDock`, `PlaybackPositionStore`; `Player.Listener` — из композабла в контроллер. |
| `connect/ConnectionManager.kt` | 1091 | `RoomSessionController`, `HostAcceptor`, `GuestConnector`, `LivenessMonitor`, `ConnectionFailureMapper`. |
| `chat/ChatRepository.kt` | 1077 | `ChatStateStore`, `IncomingReducer`, `ImageAssembler`, `ChatPersistence`. |
| `di/AppGraph.kt` | 720 | `MovieSelectionController`, `PlaybackSyncCoordinator`, `SessionForegroundController`; в DI оставить только wiring. |
| `ui/screens/ChatScreen.kt` | 732 | `MessageList`, `MessageBubble`, `Composer`, state-holder. |
| `ui/screens/JoinRoomScreen.kt` | 514 | `JoinPermissionGate`, `JoinMethods`, `StatusPanel`. |

### 3.3 Конкурентность и сеть

- `net/TcpLink.kt`: `frames.receiveAsFlow()` — single-consumer, а KDoc обещает
  нескольких подписчиков. Второй коллектор будет «съедать» кадры.
- `net/WifiNetwork.kt`: `available`/`currentNetwork` — обычные поля, пишутся из
  callback-потока `ConnectivityManager`, читаются из Main без `@Volatile`.
- `connect/ConnectionManager.kt`: транзиентность ошибки рукопожатия
  определяется по подстрокам русских сообщений («таймаут», «закрыт»).
  Типизированные исключения надёжнее.
- `connect/ConnectionManager.kt`: `DiagnosticsLog.add("UDP-ответчик запущен")`
  пишется до `bestEffort { UdpDiscovery.respond(...) }`; bind-ошибка
  проглатывается.
- `di/AppGraph.kt`: `deviceId = UUID.randomUUID()` на процесс, хотя
  `Hello.deviceId` объявлен стабильным. После перезапуска правки/удаления
  старых сообщений отвергаются, авторство в истории меняется.
- `chat/ChatRepository.kt`: `clear()` не очищает `seenReactions` (в
  `switchRoom` очищает); `markRead` шлёт по одному ack на сообщение (до 4096).
- `chat/ChatRepository.kt`: проверка владельца при edit/delete срабатывает
  только если `senderId != null` у обоих; legacy-сообщения без senderId может
  править любой.

### 3.4 Криптография

- `SecureChannel`: `psk` хранится в поле и не зануляется после вывода ключей.
- `CryptoPrimitives.decodePublicPoint` не проверяет явно, что точка лежит на
  кривой; полагается на провайдера.
- Nonce-счётчик не проверяется на переполнение/исчерпание в тестах.
- `MessageCodec` ловит только `Exception`; патологически вложенный CBOR до
  64 КБ может дать `StackOverflowError`, который не ловится.

### 3.5 Данные

- `MessageStore` и `RoomHistoryCipher` — два почти одинаковых Keystore-GCM-
  шифра; у `history.enc` нет AAD/магии, у `room_history.enc` есть.
- `MessageStore.commit`: при неудаче rename удаляет основной файл и повторяет
  rename; `fsync` нет; tmp при следующем старте не читается.
- `RoomHistoryRepository`: `Channel.UNLIMITED`; при закрытом канале задача
  выполняется на потоке вызывающего (может быть Main с Keystore/файлом).
- `RoomHistoryRepository.initAsync`: `remember/saveSession` при `!initialized`
  молча выходят — комната, созданная сразу после старта, может не попасть в
  историю.
- `MediaLibraryStore.persist()` сериализует весь JSON (до 100 записей) и
  делает `apply()` на потоке вызывающего, часто Main.

### 3.6 Производительность

- `PlayerScreen`: `positionMs/durationMs/isPlaying/syncErrorMs` читаются в корне
  композабла и обновляются каждые 500 мс; `ChatMessage` без `@Immutable` и с
  `Map` → не skippable. Дважды в секунду инвалидируется весь экран.
- `QrCode`: ZXing + `IntArray 720²` + `Bitmap` в `remember` на потоке
  композиции.
- `DiagnosticsScreen`: перечисление `NetworkInterface` на Main раз в секунду;
  `DiagnosticsLog.add` копирует список из 200 элементов на каждую строку.
- `proguard-rules.pro`: `-keep` для всего Media3/ZXing/`android.security.keystore`
  фактически отключает сжатие этих библиотек.

### 3.7 Мёртвый код

`fileSha256` в `Hello/Welcome/MediaUpdate` нигде не заполняется и не читается;
`Keepalive` не отправляется; `flushNow()`, `RemoteControlGuard.clear()`,
`MediaLibraryStore.add()` используются только тестами.

## 4. Тесты

### 4.1 Что подтверждено

- 295 `@Test` в 44 файлах, `app/src/androidTest` отсутствует.
- Сильные стороны: `MessageStore` (18 тестов, карантин/порог/rename),
  `RoomHistoryRepository` (14), `ChatRepository` (53), `PairingPayload` (14 +
  fuzz), `SyncEngine` (15 + 7), `SecureChannel`/`Handshake`/`HKDF`.
- Нет `@Ignore`, `assumeTrue`, `assertTrue(true)`; тесты истории проверяют
  правильные ветки `resetKey` (0/0/1/0/0).

### 4.2 Пробелы

| Область | Пробел |
|---------|--------|
| `PlayerScreen.kt` (1110) | 0 тестов: sync, chat dock, fullscreen, ошибки плеера. |
| `AppGraph.kt` (720) | 0 тестов orchestration: `restoreLastSession`, `selectPickedMovie`, `ensureMovieSha`, `sendFromNotification`. |
| `notify/*`, `ChatSyncService` | 0 функциональных тестов, только manifest-флаги. |
| `WifiHotspotController` / `WifiConnector` | 0 тестов. |
| `MessageSession` | Нет `Welcome`, `MediaUpdate`, приёма `ProtocolError`, обрезки полей, `close()`, идемпотентности `start()`. |
| `SettingsStore` | Тест проверяет только top-level `shouldClearMovieName`; сам store (audioOffset, powerSaving, installToken, resumePosition) не покрыт. |
| `UiSmokeTest` | 9 Compose-тестов, но без `assert*`: проверяется только наличие узлов. |
| `Formatters` | 4 из 5 функций не тестируются. |
| `MediaLibraryStore` | Нет теста битого JSON в prefs, `MAX_ITEMS=100`, сортировки. |
| Границы | Нет 65 535/65 536 для кадра, максимальной длины текста, nonce exhaustion. |
| IPv6 в TCP/UDP | Payload умеет IPv6, транспорт — нет тестов. |
| Реальный Keystore | `KeyPermanentlyInvalidatedException` только через фейки. |

### 4.3 Хрупкие тесты

1. `ChatRepositoryTest > empty history outcome does not block saving` —
   `delay(3_500)` и жёсткий `assertEquals(1, ...)`.
2. `ChatRepositoryTest > switching rooms does not overwrite previous history` —
   `delay(3_500)`, риск ложного успеха.
3. `ChatRepositoryTest > message sent during history load is merged not lost` —
   `Thread.sleep(300)` + `CountDownLatch` + реальные потоки.
4. `ConnectionManagerTest` (14 тестов) — реальные сокеты, фиксированный порт
   8988, таймауты 5–10 с.
5. `MultiUserIntegrationTest` — 3 менеджера, `withTimeout(20_000)`, несколько
   фаз reconnect.

## 5. Репозиторий и документация

### 5.1 Что в порядке

- `.gitignore` закрывает build, IDE, секреты, APK; `keystore.properties`,
  `trainchat-release.jks`, `local.properties`, `dist/` не отслеживаются.
- Секретов в истории нет (`git log -S'PRIVATE KEY'`, `-S'storePassword='` пусты).
- `LICENSE` — корректный MIT, `Copyright (c) 2026 LastBan-D`.
- 16 эффективных разрешений в merged-манифесте (17 узлов, `WAKE_LOCK` с
  `tools:node="remove"`); README сходится.
- Ветки `feature/2.3.2` и `feature/2.3.3` полностью влиты в `master`;
  незамерженных изменений нет; тег `v2.3.3` → `98e644c`.
- APK 2.3.3 — 8 299 511 байт, README «~8,3 МБ» сходится.
- Сообщения коммитов в основном осмысленные, история линейная.

### 5.2 Находки

| Приоритет | Находка |
|-----------|---------|
| high | В истории git остаётся APK `dist/TrainChat-0.5.0-wifi-apk` на 50 176 722 байт (`85a4e4c`, удалён в `950b096`). Сейчас не отслеживается, но `.git` раздут, а план утверждает «APK не в git». |
| high | README требует JDK 25, CI собирает на Java 21; toolchain в Gradle не зафиксирован. |
| medium | README неполон: нет скриншотов, раздела «Использование», установки release-APK, совместимости, вклада, бейджей. |
| medium | CI: только unit + lint; нет release-сборки, `androidTest`, ktlint/detekt, CodeQL, dependency-review, `permissions`, `concurrency`, wrapper-validation. Экшены — Node 20-поколения; GitHub уже пишет warning и принудительно запускает их на Node 24. |
| medium | Нет `SECURITY.md`, `CONTRIBUTING.md`, `CODEOWNERS`, шаблонов issue/PR, `dependabot.yml`. Для приложения с собственной криптографией SECURITY.md особенно нужен. |
| medium | Нет `.gitattributes`: `gradlew` в рабочем дереве CRLF; нужны `gradlew text eol=lf`, `*.bat text eol=crlf`, `*.jar binary`. |
| medium | Заметки 2.3.1: SHA коммита `42eef2e` и серийники Samsung/Xiaomi остались, хотя RELEASE.md запрещает SHA, а серийники — PII. |
| low | README «20–50 Мбит/с» ничем не подтверждено. |
| low | В прежней версии плана 12.12 — «фактологические Данные» с заглавной «Д» (исправлено при перезаписи). |
| low | `docs/releases/2.3.3.md` обещает «Try again», UI говорит «Повторить». |
| low | «E-б» не расшифровано ни в одном документе. |
| low | `CHANGELOG.md` без дат; релизные заметки 2.3.2/2.3.3 без даты, 2.3.1 с датой. |
| low | `master` содержит 2.4-фиксы, но `versionName` всё ещё 2.3.3; процесс «version bump отдельным коммитом» не соблюдён. |
| low | 163 коммита, ни один не подписан; теги `v1.6.0`–`v2.1.7` lightweight. |

## 6. План 12.12 против факта

| Пункт плана | Факт | Статус |
|-------------|------|--------|
| CI исправлен, зелёный | `c0f0ac6` — success; `c365655` (HEAD) — failure по таймауту | частично |
| 295 тестов, 0 падений, lint без ошибок | подтверждено локально | выполнено |
| Compose UI-тестов как класса нет | есть 9 Robolectric-Compose-тестов (`UiSmokeTest`), но smoke-level | неверно |
| Секреты и APK не в git | секретов нет; APK не отслеживается, но 50-МБ blob в истории | неверно для истории |
| Заметки 2.3.1 очищены от versionCode/SHA | SHA коммита и серийники остались | неверно |
| `resetKey` не удаляет исправный ключ | реализовано и покрыто тестами | выполнено |
| `BoundedStringSet` защищает от флуда | защищает id/ack, но не `onReaction` | частично |
| `hostAddress` валидируется | реализовано для QR и ручного ввода | выполнено |
| QR-гонка исправлена | `AtomicBoolean disposed` + проверки | выполнено |
| `history.enc` в карантин | реализовано; ключ не трогается при битом теге | выполнено |
| 2.4: подписанные личности | не начато | перенесено |
| 2.4: AAD для `history.enc` | не начато | перенесено |
| 2.4: `TcpServer` в сети комнаты, канал уведомлений | не начато | перенесено |
| 2.4: Compose UI-тесты, Node 24, release в CI | не начато | перенесено |
| 2.4: API 31–35 | не начато | перенесено |
| 2.4: рефакторинг god-классов | не начато | перенесено |

## 7. Приоритетные рекомендации

### High — до любых новых функций

1. **Стабилизировать CI.** Убрать фиксированный порт 8988, заменить
   `delay(3_500)`/`Thread.sleep` на виртуальное время, вынести реальные
   сокет-тесты в отдельный тег/задачу, добавить `@Timeout`, загружать
   `test-results/**` и `reports/**` при падении. Критерий: три зелёных прогона
   подряд, включая docs-only коммит.
2. **Закрыть OOM через реакции.** Проверять `messageId.length <= 128` и
   `senderId.length <= 128` до добавления ключа; добавлять ключ только если
   сообщение найдено; тесты на 4096 неизвестных id и максимальную длину.
3. **Закрыть pre-auth DoS.** Лимит на IP, отдельный pre-auth пул, первый кадр
   за 1–2 с, отказ до ECDH-keygen; вынести лимитер в чистый класс и покрыть
   тестами.
4. **Сделать `SecureChannel` fail-closed.** При ошибке AEAD закрывать `raw` и
   `frames`, уведомлять `MessageSession`; тест на битый кадр.
5. **Исправить документы.** JDK 21+/25, «16 в merged-манифесте», убрать
   «PRIVATE-уведомления» до исправления канала, убрать/обосновать
   «20–50 Мбит/с», исправить «CI зелёный», «Compose UI-тестов нет»,
   «APK не в git»; почистить заметки 2.3.1.
6. **Обновить CI-экшены.** `checkout@v7`, `setup-java@v6`,
   `android-actions/setup-android@v4`, `gradle/actions/setup-gradle@v6`,
   `upload-artifact@v7`; `permissions: contents: read`, `concurrency`,
   кэш с учётом lockfiles и verification-metadata.

### Medium

1. Перенести сборку фото и нарезку base64 в `Dispatchers.Default`; заменить
   посимвольную нарезку на `chunked`.
2. Сделать запись `RoomHistoryRepository` атомарной: не писать напрямую в
   основной файл, сохранять tmp как единственную копию, добавить `fsync`.
3. `authToken`: не отправлять токен хоста, сделать per-host/rotating,
   привязать к установке; тесты на переподключение.
4. `WifiNetwork`: `@Volatile`/`StateFlow` для `available`/`currentNetwork`.
5. `PlayerScreen`: вынести 500-мс тик в отдельный композабл/state-holder,
   `@Immutable` для `ChatMessage`.
6. Тесты: `SettingsStore` (реальный store), `Formatters`, `MessageSession`,
   битый JSON в `MediaLibraryStore`, asserts в `UiSmokeTest`.
7. Вынести строки в `strings.xml`.
8. Добавить `SECURITY.md`, `CONTRIBUTING.md`, `.gitattributes`, шаблоны,
   `dependabot.yml`; расширить `.gitignore` (`Thumbs.db`, `.vscode/`, `*.pem`,
   `*.key`, `.env*`).
9. README: бейджи, скриншоты, установка APK, использование, совместимость,
   тесты/сборка.

### Low

1. Почистить ProGuard (убрать широкие `-keep`, `android.security.keystore`).
2. Удалить мёртвые `fileSha256`, `Keepalive`, `flushNow()`, `add()`,
   `RemoteControlGuard.clear()` или задействовать их.
3. `QrCode` — `produceState` + `Dispatchers.Default`; `DiagnosticsScreen` — IO
   и троттлинг.
4. Прогнать API 31–33 на эмуляторах; добавить `androidTest` и emulator-runner
   в CI; проверить уведомления на локскрине.
5. Подписывать теги/коммиты; унифицировать annotated-теги.
6. Решить судьбу 50-МБ APK в истории — только с отдельного согласия
   (переписывание истории и force-push).

## 8. Что сделано хорошо

- Чистая абстракция `FrameChannel`: протокол и чат не знают о шифровании.
- Единственный читатель сокета, ограниченные очереди, watchdog записи,
  read-timeout только на handshake.
- PSK-HMAC + эфемерный ECDH + HKDF-SHA256, раздельные ключи на направление,
  AES-256-GCM со счётчиком-nonce, `MessageDigest.isEqual`, явный `FAIL`.
- UDP: HMAC с привязкой к адресу источника и constant-time сравнением.
- История: non-exportable Keystore-ключ, AAD+magic+legacy у комнат, карантин
  повреждённого файла, `HistoryLoad.Error` запрещает запись, tmp+rename.
- `generation`-счётчики, `peerJobs`, `bestEffort`, лимиты памяти
  (`MAX_TRACKED_IDS`, `capImageMemory`, `compactImages`).
- Манифест: `allowBackup=false`, `dataExtractionRules`, `FLAG_SECURE` на QR,
  sensitive-clipboard, `exported=false`, immutable PendingIntent, без
  `WAKE_LOCK`.

## 9. Доказательства

- Локально: `:app:testDebugUnitTest :app:lintDebug` → 295 tests, 0 failures,
  0 errors, 0 skipped; `BUILD SUCCESSFUL`.
- CI `c0f0ac6`: success.
- CI `c365655` (HEAD): failure, `ConnectionManagerTest > closing a stale
  established attempt keeps the live session`, `TimeoutCancellationException`.
- `git cat-file -s 731a62a2...` → 50 176 722 байт (`dist/TrainChat-0.5.0-wifi-apk`).
- `dist/TrainChat-2.3.3-release.apk` → 8 299 511 байт.
- `AndroidManifest.xml`: 17 `<uses-permission>`, из них `WAKE_LOCK` с
  `tools:node="remove"` → 16 эффективных.
