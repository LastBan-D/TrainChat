# Аудит закрытия этапа 1 — стабилизация

**Дата:** 15.12.2026

**Проект:** TrainChat 2.4.0, этап 1 (R1-01…R1-09)

**Итог:** стабилизационные изменения реализованы; все девять пунктов этапа закрыты. Релиз 2.4.0 не принят и не опубликован: полный релизный прогон и проверка на реальных/OEM-устройствах остаются отдельным gate.

## Проверка пунктов плана

| ID | Выполнено | Проверочные материалы |
|---|---|---|
| R1-01 | Отправка теперь завершается `Failed` при ошибке, отмене или смене комнаты; retry проверяет комнату и поколение сессии. Edit/delete/react возвращают результат, ошибки видны; edit оптимистичный с откатом; send/edit ограничены 4096 символами. | `ChatRepositoryTest`, `ChatSigningTest`, `VirtualPhonesIntegrationTest`, UI smoke-тест повтора ошибки истории. |
| R1-02 | Статус FGS и текст playback-уведомления синхронизированы; однократное объяснение/повтор запроса notification permission различает первый отказ и переход в Settings. Approval при свёрнутом приложении явно ограничен, причина показана пользователю. | `ChatSyncService`, `NotificationChannels`; `ManifestContractTest`, `NotificationChannelsTest`, `SessionActionReceiverLogicTest`. |
| R1-03 | Отказ Wi-Fi больше не запускает общую сеть автоматически; добавлены Allow/Settings и ручной путь камеры; частичный доступ к медиатеке можно запросить повторно. | `WifiPermissionsTest`, `MediaPermissionsTest`; instrumented `mediaPermissionDeniedShowsRetryError` на API 31 и 36. |
| R1-04 | Убрана автоматическая WPA3-повторная попытка после отмены/неясного результата; добавлены backoff и binding TCP/UDP-сокетов к выбранной Wi-Fi `Network`; liveness вынесен на IO с интервалом 5 с и таймаутом 18 с. | `WifiRetryPolicyTest`, `ConnectionManagerTest`, `VirtualPhonesIntegrationTest`; код `WifiNetwork`, `GuestConnector`, `UdpDiscovery`, `LivenessLoop`. |
| R1-05 | Host TCP server связывается с адресом комнаты, закрывает сокет и завершается при ошибке bind; адреса интерфейсов собираются через `ConnectivityManager` links. | `TcpServerTest` проверяет bind к адресу и отказ для недоступного адреса. Реальные OEM-интерфейсы см. ограничения ниже. |
| R1-06 | После `ENDED` solo/host возвращается к началу и запускает видео; fullscreen скрывает system bars; Back снимает fullscreen перед выходом; buffering/error состояния видимы. | P-01 вручную пройден на API 36; изображения в `evidence/2026-12-15-stage1/`. `PlaybackControllerReleaseTest` выполняется на обоих API. |
| R1-07 | Усилена атомарная запись и обработка карантина; schema version сохраняется, неизвестная версия не затирает данные; resume-ключи стабильны, install token обёрнут Keystore AES-GCM; очистка истории комнат удаляет `lastSession`. | `AtomicFileWriterTest`, `HistoryRecoveryTest`, `MessageStoreTest`, `RoomHistoryRepositoryTest`, `SettingsStoreTest`; instrumented миграции 2.3.2/2.3.3 на API 31 и 36. |
| R1-08 | Зафиксирован порядок по локальной последовательности; ограничены поля пира, pending images, base64 и декодирование; запрещена подмена автора/слота; UI сообщает лимиты истории. | `ChatRepositoryTest`, `ChatImageStorageTest`, `ImageChunkAssemblerTest`, `VirtualPhonesIntegrationTest`. |
| R1-09 | Join защищён `FLAG_SECURE` и отключён autofill; чувствительный clipboard очищается на stop; диагностический вывод маскирует сетевые данные; playback-уведомление приватное; ошибки QR/сжатия/EXIF показываются, URI grants освобождаются. | `MainActivitySmokeTest`, `UiSmokeTest`, `ManifestContractTest`; проверка Android-разрешения отказом на API 31 и 36. |

## Прогоны

- `:app:testDebugUnitTest`: **459 тестов**, 0 failures, 0 errors, 0 skipped.
- `:app:connectedDebugAndroidTest`: **API 31 — 9/9**, **API 36 — 9/9**, 0 failures/errors/skipped на каждом. Включает UI smoke, отказ разрешения медиатеки, миграцию истории и освобождение плеера.
- `:app:ktlintCheck`, `:app:detekt`: успешно.
- `:app:lintDebug`: 0 ошибок, **38 предупреждений и 5 подсказок**. Среди предупреждений — lint-рекомендации к синхронному `SharedPreferences.commit()` (синхронная фиксация выбрана для настроек этапа) и прочие API/style-рекомендации. Полный lint не чистый; findings перечислены в `app/build/reports/lint-results-debug.html`.
- `git diff --check`: ошибок пробелов нет; Git сообщает о преобразовании LF/CRLF в рабочей копии.

## Ручной P-01

Прогон выполнен на `TrainChat_API36 (AVD)`, serial `emulator-5554`, Android 16 / API 36, на debug APK SHA-256 `B9749D560DD0D0136A4921063F5A1001D8E4D92F95FB0C3085E06EF2F9D98EFD`. Использован локальный `test.mp4` длительностью 1:01; сценарий выполнялся без комнаты.

Стартовал playback; остановил на 0:09 (кнопка сменилась на «Играть»), переместил seek на 0:52 и подтвердил смену кадра; после завершения короткого клипа повторный запуск пошёл с начала. Перевёл устройство в landscape и обратно. Fullscreen убрал системные панели; Back вернул обычный экран плеера, следующий Back вернул в библиотеку.

Наблюдение seek с состоянием и временем сохранено в [`P01-seek-observation.txt`](evidence/2026-12-15-stage1/P01-seek-observation.txt).

![Пауза на 0:09](evidence/2026-12-15-stage1/P01-paused.png)

![Fullscreen без системных панелей](evidence/2026-12-15-stage1/P01-fullscreen.png)

![Плеер после поворота в landscape](evidence/2026-12-15-stage1/P01-landscape.png)

![Back из fullscreen вернул обычный режим плеера](evidence/2026-12-15-stage1/P01-back-from-fullscreen.png)

![После окончания короткого клипа playback запущен с начала](evidence/2026-12-15-stage1/P01-ended-replay.png)

## Ограничения аудита и релиза

- Wi-Fi off/on, общая Wi-Fi-сеть при включённом cellular, поведение hotspot/WPA3 и OEM-имена интерфейсов проверялись тестами политики/сокетов и кодом binding, но не на физических телефонах. Это оставлено для device acceptance.
- P-01 вручную проверен на API 36 в solo-сценарии; UI-цепочка Back при подключённом чате и dock не проверялась с двумя реальными устройствами. Instrumentation на API 31/36 прошёл, но не заменяет такую сетевую приёмку.
- Этап 1 проверен на debug APK. Предыдущий подписанный `dist/TrainChat-2.4.0-release.apk` относится к исходному состоянию этапа 0 и не содержит этих изменений; перед публикацией нужна новая сборка и полная релизная матрица из раздела 1 плана.

Отчёт фиксирует закрытие инженерного этапа 1 и не является приёмкой или разрешением публикации 2.4.0.
