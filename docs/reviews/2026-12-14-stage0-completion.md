# Этап 0: выполнение оставшихся задач — 14.12.2026

Продолжение [аудита этапа 0](2026-12-14-stage0-audit.md). Все изменения сделаны
в рабочем дереве ветки `plan/2.4-acceptance` поверх `49e9580`. Публикация
2.4.0 не выполнялась.

## Что сделано

### R0-03. Media-FGS и уведомление плеера

- Добавлен `service/PlaybackService` (`MediaSessionService`,
  `foregroundServiceType="mediaPlayback"`, `exported=false`) с
  `DefaultMediaNotificationProvider`, каналом `playback`
  (`IMPORTANCE_LOW`, `VISIBILITY_PRIVATE`) и кнопкой Stop.
- `PlaybackNotification` удалён из композиции `PlayerScreen`: уведомление и
  foreground-режим больше не исчезают при переходе в чат/настройки.
- `PlaybackController.mediaSession` создаёт `MediaSession` с `sessionActivity`
  на `MainActivity`, кнопками play/pause/stop и generation-счётчиком после
  `release()`. `PlaybackController.release()` освобождает `MediaSession` и
  `ExoPlayer` (повторный вызов безопасен), `PlaybackService.onDestroy`
  вызывает его, Stop в уведомлении останавливает сервис.
- Audio focus и `AUDIO_BECOMING_NOISY` сохранены в `PlaybackController.get`.
- `ChatSyncService` больше не объявляет лишний тип `mediaPlayback`.

### R0-04. Глобальная «пауза в фоне»

- Добавлен `di/BackgroundPauseController` на `ProcessLifecycleOwner`:
  `ON_STOP` → пауза при включённой настройке и наличии плеера,
  `ON_START` → сброс `backgroundPaused`; решение вынесено в чистую функцию
  `decideBackgroundPause`.
- Observer удалён из `PlayerScreen` (раньше был привязан к
  `NavBackStackEntry` и ставил паузу при переходе в чат).
- `AppGraph.setAppVisible` больше не сбрасывает `backgroundPaused` по
  `onPause` Activity.
- Явный play из шторки/локскрина в фоне снимает фоновую паузу у гостя.
- Добавлена зависимость `androidx.lifecycle:lifecycle-process`; lock-файл и
  verification-metadata обновлены штатными Gradle-задачами.

### R0-05. Process death и восстановление сессии

- `LastSession` получил поле `stage` (`hosting`/`connected`, default
  `connected`) с обратной совместимостью JSON; `RoomHistoryRepository`
  публикует `loaded`.
- `MainActivity` потребляет `EXTRA_OPEN_CHAT` один раз (`removeExtra`) и
  вызывает `setIntent` в `onNewIntent`.
- `AppGraph`: одноразовый `consumeOpenChat`, отложенное открытие чата
  `pendingOpenChat`, `isChatSessionReady()` (комната + загруженная история),
  `hasSavedSession()` через `isSavedSessionUsable`.
- `SessionRestorePolicy` и `AppNavHost`: защищённые маршруты `chat/watch/join/
  create` после kill без сохранённой сессии уводят на Home; при сохранённой
  сессии выполняется восстановление, уведомление не открывает пустой чат,
  ожидается загрузка истории; неудачное восстановление снимает мёртвый
  Chat/Player.
- `rememberSaveable`: черновик, id ответа/редактирования, photoRoom в
  `ChatScreen`; черновик в `ChatDock`; `chatState`, `controlsVisible`,
  `fullscreen` в `PlayerScreen`; поля Join и `lastPayload` (encode-строка);
  поиск/вид в `LibraryScreen`.

### R0-06. Целостность чата и управляющих сообщений

- **Фото:** `ChatMessage.senderKey`; `ImageChunkAssembler` хранит
  `(senderId, senderKey)`, не перезаписывает pending другим автором/ключом,
  отклоняет чанк с чужим/пустым автором или ключом; `ChatInbox` отклоняет
  повторный заголовок существующего сообщения с другим `senderId`/`senderKey`
  и проверяет автора/ключ перед `replaceImage`.
- **Ack:** `ChatAck` получил `senderId/senderKey/to/signature`; подпись
  `MessageSigner.ackPayload`; авто-ack и `markRead` подписываются; хост
  проверяет и ретранслирует только подписанный ack; гость проверяет подпись
  и пин ключа; `ChatInbox.onAck` принимает только `to == localId` от
  непустого `senderId` и не понижает `Read`.
- **Ready/Media:** `ReadyState` на хосте меняет только запись своей сессии;
  гостевой `MediaUpdate` не ретранслируется другим как медиа хоста;
  неизвестные сообщения гостя не попадают в общий поток.
- **Playback:** `PlaybackCommand` подписывается (`senderId/senderKey/
  signature`), хост принимает только подписанную команду от сессии и не
  ретранслирует её; `positionMs` команд и якорей ограничен `0…7 суток`,
  `targetFor` защищён от переполнения, `SyncCoordinator` клампит seek и
  публикацию.
- **Hello/replay:** `SecureChannel` вычисляет SHA-256 channel binding из
  эфемерных ключей; `MessageSession` включает binding в proof `Hello`,
  проверяет его и отклоняет повторный `Hello` после Ready.
- **Host key pinning:** QR v5 содержит ключ подписи хоста
  (`PairingPayload.hostSigningKey`), гость строго сверяет его с ключом
  `Hello`; для legacy QR без ключа действует TOFU-пин в `SettingsStore` по
  roomId. QR v4/v3 продолжают читаться.
- `SECURITY.md` и `CHANGELOG.md` обновлены.

### R0-07. CI и release-артефакт

- Все action в `ci.yml`, `codeql.yml`, `dependency-review.yml` закреплены
  полным SHA с комментарием версии; `actions/dependency-review-action@v5`
  заменён на существующий тег v5.0.1 (прежний `@v5` не существовал).
- В CI добавлена явная проверка JDK 21 (`java -version`).
- Проверка release APK вынесена в `.github/scripts/verify-release-apk.sh`
  (подпись v3, CN, SHA-256 сертификата, versionCode/versionName, minSdk 31,
  debuggable=false, allowBackup=false, 16 разрешений без WAKE_LOCK, размер и
  SHA-256 APK); шаг CI вызывает скрипт, `RELEASE.md` обновлён.
- Скрипт проверен локально на `dist/TrainChat-2.4.0-release.apk`.

## Новые/обновлённые тесты

- `BackgroundPausePolicyTest`, `PlaybackControllerTest`,
  `SessionRestorePolicyTest` (включая JSON-совместимость `LastSession`).
- `NotificationChannelsTest`: канал `playback` (`LOW`, `PRIVATE`).
- `ManifestContractTest`: `PlaybackService` не экспортирован и имеет тип
  `mediaPlayback`.
- `PairingPayloadTest`: v5 с ключом хоста, невалидный ключ, чтение v4.
- `SecureChannelTest`: channel binding совпадает у сторон и уникален для
  рукопожатия.
- `MessageSessionTest`: привязка proof к транскрипту, повторный Hello,
  совпадение/несовпадение закреплённого ключа хоста.
- `ChatRepositoryTest`: чужой заголовок/ключ не перехватывает pending-фото,
  ack не тому адресату игнорируется, `Read` не понижается.
- `SyncEngineTest`: якоря/команды с `positionMs` вне диапазона игнорируются.
- `SwitchableTransportTest`: хост принимает только подписанные
  `PlaybackCommand`/`ChatAck` от проверенного участника, команды не
  ретранслируются другим гостям.

## Статус

Этап 0 закрыт 14.12.2026 коммитом `f9e032d5d9fb11f89e6fd620ee3b28b9fd94f743`.
Из `PLAN.md` удалены задачи и условия, требовавшие действий человека:
R0-08 (физические устройства), офлайн-копии/восстановление ключа, отдельное
подтверждение матрицы владельцем, согласие владельца по модели угроз,
решение GitHub-only/Play и двухтелефонные проверки. Дальше по плану —
этап 1 «Стабилизация»; публикация 2.4.0 по-прежнему требует прохождения
этапов 1–3 и релизного gate.
