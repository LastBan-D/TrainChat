# TrainChat 2.4.0 — полный аудит плана

> **Исторический документ.** Основная часть ниже до раздела «Дополнение от
> 16.12.2026» — срез на 15–16.12.2026 до решения владельца об автономной
> приёмке и до публикации; фразы «этап не закрыт», «R6-05/R6-06 не
> выполнены», «публикация заблокирована» относятся к тому моменту.
> Актуальный итог 2.4.0 — в разделах «Публикация 2.4.0» и «Итог этапа 6» в
> конце; исправления, выпускаемые после релиза, относятся к 2.4.1.

**Дата аудита:** 15.12.2026  
**Область:** все пункты R0-01…R6-06 и решения по предложениям этапа 7.  
**Ветка/исходный HEAD при начале проверки:** `plan/2.4-acceptance`, `92c37a18356a3138778dbaa859d39bedfdd8f05a`. В этой точке рабочее дерево уже содержало незакоммиченные изменения этапов 4–5; они сохранены и проверены. Позже был опубликован локальный кандидат `e5eaeaa`, но follow-up по retention удалил автоматические лимиты, поэтому его APK/AAB superseded и не подходят к релизу.
**Решение на момент аудита:** локальные автоматические gates follow-up-изменений проходят, но этап 6 и публикация не закрыты. До чистого SHA после retention-изменений, полной ручной матрицы на APK этого SHA и hosted CI тег/Release запрещены.

## Сводка проверок текущего дерева

| Проверка | Результат | Ограничение/артефакт |
|---|---|---|
| JVM unit/Robolectric | 505 тестов, 0 failures, 0 errors, 0 skipped | `app/build/test-results/testDebugUnitTest/` (локальный follow-up run) |
| Instrumentation | API 31: 16/16; API 36: 16/16; ошибок и пропусков нет | Два AVD `TrainChat_API31` и `TrainChat_API36b`; `app/build/outputs/androidTest-results/connected/debug/` |
| Python | 14/14 | `python -m unittest discover -s tools` |
| Locale parity | ключи, plural-формы и placeholders совпадают | `python tools/check_locales.py` |
| JaCoCo | 27,61% line coverage, gate 25% пройден | `app/build/reports/coverage/test/debug/report.xml` (локальный follow-up run) |
| Lint / ktlint / detekt | успешно; lint без errors | `app/build/reports/lint-results-debug.html`; остаются Android compatibility warnings/hints |
| Process-death smoke | API 31 и API 36 пройдены | `python tools/process_death_smoke.py`, debug package |
| Baseline Profile | повторно сгенерирован после retention-изменений на API 36 AVD; 15 851 rules, 1 643 192 bytes; API36 benchmark прошёл | `app/src/release/generated/baselineProfiles/baseline-prof.txt`; `coldStartup` пропускается profile-generation runner, startup profile rules не генерируются |
| APK packaging | подписанный release APK проверен, 2.4.0/36, minSdk 31, 16 permissions, `WAKE_LOCK` отсутствует | Предварительный артефакт из незакоммиченного дерева, не публикационный кандидат: SHA-256 `fe582fd8e81c0a53479181083d65836b5d355f548a2f1591a1a0d6392d6648b9`; verifier подтвердил v3 и production cert SHA-256 `57924ea72ad0e2a935d0d7928acc9275f1c3e767f8c0600db5e0418ff1cb7d9d` |
| AAB | Gradle собрал AAB; `jarsigner -verify` вывел `jar verified`; пакет/version проверены по APK | Предварительный AAB SHA-256 `9b2d07346e6e4460be4787b35112d1894c918969135e7e473cb4d0d5c49dda55`, 9 109 302 bytes. Нужен повтор из чистого финального SHA и отдельная проверка bundle manifest |
| Реальная ручная проверка GitHub | кнопка Settings отправила запрос; UI показал последнюю опубликованную версию 2.3.3 | Проверена одна явная проверка на API 36, не фоновый сетевой мониторинг |
| Release smoke | Чистый APK e5eaeaa холодно установлен и запущен на API 31/36; отдельно проверен install update поверх 2.3.3 на d089018 | [`release-candidate-e5eaeaa.txt`](evidence/2026-12-15-full-plan/release-candidate-e5eaeaa.txt). Сохранение созданных сообщений/фото/реакций не подтверждено |

Первая попытка lint нашла нарушения форматирования в добавленном Android-тесте и новые Detekt findings в затронутом коде; они исправлены. Повторный запуск `lintDebug`, `ktlintCheck`, `detekt` прошёл. В диагностическом выводе `jarsigner` для AAB также есть стандартное предупреждение о self-signed сертификате и чтении ZIP entries через `JarInputStream`; подпись подтверждена `jar verified`, fingerprint совпал с ожидаемым production certificate. Артефакты из незакоммиченного дерева приведены только для трассировки, публиковать их нельзя.

## Чистый локальный кандидат и дополнительные наблюдения

После первого аудита исходники зафиксированы чистым коммитом `d0890181d3ccae5d7b97a981c41db328c02e2b68`. APK/AAB из этого коммита собраны заново; это последний чистый кандидат до исправления отображения rate-limit ошибки:

| Артефакт | SHA-256 | Размер | Проверка |
|---|---|---:|---|
| APK | `b291221c3059ed9e3262ec3e70b82c7577c4f0548ebc6c32f796e3087e404dba` | 6 824 691 bytes | `verify-release-apk.sh`: 2.4.0/36, v3, ожидаемый CN/fingerprint, minSdk 31, 16 permissions, no `WAKE_LOCK`; `aapt dump badging`: `dev.trainchat` |
| AAB | `c01293b082a2d68394d6b979267704a32d00c734f320a9c380a3d6eefcb2f37c` | 9 108 441 bytes | `jarsigner -verify` → `jar verified`; `bundletool validate`; `bundletool dump manifest`: `dev.trainchat`, version 2.4.0 / 36; сертификат совпадает с APK |

Последний кандидат до follow-up по retention собран из чистого SHA `e5eaeaa4109e017b62c51abc9a640d8d21e0abe4`:

| Артефакт | SHA-256 | Размер | Проверка |
|---|---|---:|---|
| APK | `c49ab423cc5a997d985a74d826082034e6d79ea3abc8919910d7519671727f71` | 6 825 895 bytes | verifier прошёл: `dev.trainchat`, 2.4.0/36, v3, cert SHA совпадает, minSdk 31, 16 permissions, no `WAKE_LOCK` |
| AAB | `1b5460db4f755d6ab4e26a9e6cd1afe913f705db1bfdef324f6c950098018cea` | 9 109 430 bytes | `jarsigner -verify`, `bundletool validate`, manifest `dev.trainchat` / 2.4.0 / 36 прошли; cert SHA совпадает |

Отчёт повторной сборки и фактически непроверенные сценарии собраны в [`release-candidate-e5eaeaa.txt`](evidence/2026-12-15-full-plan/release-candidate-e5eaeaa.txt), ответ ручной проверки версии — в [`github-check-e5eaeaa.txt`](evidence/2026-12-15-full-plan/github-check-e5eaeaa.txt), снимок UI: ![GitHub rate-limit status on API 36](evidence/2026-12-15-full-plan/api36-settings-github-rate-limit.png). Этот APK/AAB superseded после снятия ограничений истории.

На обоих AVD команда `adb install -r` установила этот подписанный APK поверх `TrainChat 2.3.3` (versionCode 35), затем cold start завершился `Status: ok` (API31: 956 ms, API36: 1496 ms). На API31 до обновления была создана пустая host-комната; после обновления вкладка Rooms показала её как recent room. Это **не подтверждает** сохранение ранее созданных сообщений/фото/реакций: такой пользовательской истории в этой паре не было. API36 host/guest-соединение не завершилось, поэтому сетевые сценарии остаются непроверенными на этом кандидате.

При нажатии ручной кнопки GitHub API сначала вернул последнюю опубликованную 2.3.3 на предыдущем локальном APK, а позже ответил HTTP 403 `rate limit exceeded`. Android connectivity и DNS были доступны. В `d089018` это отображалось как ошибка интернет-соединения; исправление классификации GitHub rate-limit как временной недоступности внесено после этого коммита и ещё требует чистой пересборки. До успешного запроса на новом кандидате ручная проверка не считается пройденной.

## Этапы 0–5: аудит по каждому ID

Этапы 0–5 оценены по критериям `PLAN.md` и специализированным отчётам. Более поздние отчёты и результаты на текущем дереве имеют приоритет над исходными снимками. Этап 0 опирается на отчёт завершения от 14.12, который дополняет его исторический аудит. Пункты с отмеченными ограничениями не трактуются как безусловная проверка на физических устройствах.

| ID | Статус по критерию | Код/доказательство | Ограничение и актуальность |
|---|---|---|---|
| R0-01 | Закрыт по аудиту | key/config вынесены за пределы repo; `docs/reviews/2026-12-14-stage0-completion.md` | В этом запуске значения секрета не читались; перед публикацией повторить ACL/наличие ключа. |
| R0-02 | Закрыт | U/C/P/M/N/L matrix содержится в `PLAN.md`, этап 3 имеет подробный сценарный отчёт | Исторические APK этапа 3 устарели для 2.4.0 final. |
| R0-03 | Закрыт на этапе 0 | `PlaybackService`, MediaSession, foreground playback; stage0 completion; последующая проверка R3/R5 | В текущей сборке нужен релизный повтор полной фоновой матрицы. |
| R0-04 | Закрыт на этапе 0 | `BackgroundPauseController`, policy tests; stage0 completion / unit suite | Длительные OEM фоновые ограничения не проверялись. |
| R0-05 | Закрыт по AVD/test evidence | `SessionRestorePolicy`, `rememberSaveable`, process-death; stage0 completion, stage5 audit, текущий debug smoke 31/36 | Текущая проверка debug; финальный release smoke входит в R6. |
| R0-06 | Закрыт по тестам протокола/криптографии | Подписанные ack/playback, авторство фото, channel binding, host key pinning; stage0 completion | Межсетевые сценарии ограничены двумя AVD; независимый cross-process harness не поставлен (см. R5-02). |
| R0-07 | Закрыт по реализации и локальному CI-пути | pinned actions, JDK 21, release verifier; `.github/workflows/ci.yml`, `.github/scripts/verify-release-apk.sh` | Hosted workflow и CodeQL в этой задаче не запускались. |
| R1-01 | Закрыт | `ChatRepositoryTest`, `ChatSigningTest`, `VirtualPhonesIntegrationTest`; `2026-12-15-stage1-audit.md` | Изменения этапа 4–6 требуют проверки на финальном release APK. |
| R1-02 | Закрыт | уведомления/FGS, разрешение notification, manifest и session-action tests; stage1 audit | На реальных OEM Android не проверено. |
| R1-03 | Закрыт | `WifiPermissionsTest`, `MediaPermissionsTest`, instrumentation на API 31/36; stage1 audit | Воспроизводимость зависит от системных permission dialog; физического устройства нет. |
| R1-04 | Закрыт | `WifiRetryPolicyTest`, `ConnectionManagerTest`, `VirtualPhonesIntegrationTest`; stage1 audit | Wi-Fi/cellular switching и WPA3 не проверялись на телефонах. |
| R1-05 | Закрыт по реализации/сокет-тестам | `TcpServerTest` проверяет bind и недоступный адрес; stage1 audit | OEM interface naming/реальные сетевые интерфейсы требуют device acceptance. |
| R1-06 | Закрыт с ограничением | `PlaybackControllerReleaseTest`; P-01 вручную на API 36, evidence в stage1 audit | Ручной dock/chat Back-flow на двух физических устройствах не проверялся. |
| R1-07 | Закрыт | atomic write/recovery, schema migration, encrypted token tests; stage1 audit | Текущая per-room migration дополнительно проверена в R6 instrumentation. |
| R1-08 | Закрыт для исходного релиза; политика 2.4.0 расширена | лимиты payload/image/order/author tests; stage1 audit; R6 retention tests | Этап 1 исторически ограничивал активный список 200 сообщениями/10 фото. В 2.4.0 это вытеснение убрано: все комнаты, сообщения и фото хранятся до явной очистки; остаются ограничения свободного места и объёма памяти устройства. |
| R1-09 | Закрыт по тестам и дереву UI | `FLAG_SECURE`, clipboard, redaction, QR/URI checks; stage1 audit | Не заменяет отдельный TalkBack прогон R4-01. |
| R2-01 | Закрыт | state-holder/component tests; `2026-12-15-stage2-audit.md` | UI composition coverage — Robolectric/AVD. |
| R2-02 | Закрыт | router/verifier/roster, peer queues и partial delivery; stage2 unit/stress tests | Трёх-peer stress не расширяет пользовательский релизный предел; multi-peer расширение отложено. |
| R2-03 | Закрыт | архитектурные Python guards, ports, enums и connection policies; stage2 audit | Критерий подтверждён автоматическими guards, не отдельным архитектурным review сторонней команды. |
| R2-04 | Закрыт по StrictMode | I/O вынесен на IO; instrumented StrictMode API 31/36; stage2 audit | AVD frame-overrun высокий; отсутствие физического jank не утверждается. |
| R2-05 | Закрыт по локальным сборкам/CI-конфигурации | JDK 21, pinned actions, JaCoCo, Baseline Profile, macrobenchmark; stage2 audit | Hosted CI на текущем SHA не выполнен. Baseline Profile повторно сгенерирован локально на API 36. |
| R2-06 | Закрыт | old/current/future golden schemas; migration instrumented tests; stage2 audit | Установленные fixtures не покрывают OEM-specific storage failures. |
| R3-01 | Закрыт на прежнем release APK | Полная матрица U/C/P/M/N/L; `2026-12-15-stage3-audit.md` | Этот APK SHA `44b036…` устарел после изменений этапов 4–6. Матрицу нужно повторить на финальном SHA. |
| R3-02 | Закрыт на прежнем APK | Два AVD API 31/36, общая сеть/hotspot, текст/фото/seek/reconnect; stage3 audit | Не доказывает работу на физических сетевых чипах. |
| R3-03 | Закрыт на прежнем APK | Media controls, lock screen, quick reply; stage3 audit | Финальный APK должен повторить release acceptance. |
| R3-04 | Закрыт по прежнему APK и текущему debug smoke | kill на Chat/Player/Join в stage3; process-death script API31/36 | Текущая release matrix ещё не повторена полностью. |
| R3-05 | Закрыт на прежнем APK | partial media access/revoke/retry на API36; stage3 audit | Требуется повторить затронутый сценарий на финальном релизе по необходимости. |
| R4-01 | Закрыт с ручным ограничением | `AccessibilityContrastTest`, semantics/UI tree; `2026-12-15-stage4-audit.md` | TalkBack вручную и Accessibility Scanner не выполнены; Scanner отсутствует в AVD. |
| R4-02 | Закрыт | destructive confirmations, search reset, single-top, in-flight guard; stage4 audit | Проверки на AVD; не внешний usability review. |
| R4-03 | Закрыт по ресурсам/автоматике и экранным сценариям | resources/plurals, 200% font, landscape/tablet, evidence stage4 | Полнота русского/английского языка для 2.4.0 дополнительно закрывается locale parity и locale tests; human copy edit не является машинным gate. |
| R4-04 | Закрыт с ограничением оценки | cold-start benchmark и Baseline Profile; stage4 audit | Высокий frame-overrun эмулятора; аппаратный jank/leak profiler не проверен. |
| R4-05 | Закрыт | Diagnostics redaction, encrypted install token, private channels; stage4 audit | Нет телеметрии в проверенном dependency/source inventory; пользовательский ручной export логов остаётся возможным. |
| R5-01 | Закрыт по автоматическим тестам | уведомления/service/player/photo/process death; stage5 audit и текущие 502 JVM tests | Автоматические gates локально повторены на `e5eaeaa`; hosted workflow ещё не прошёл. |
| R5-02 | Закрыт с ограничением | ручной host/guest сценарий stage3 и `VirtualPhonesIntegrationTest`; stage5 audit | Нет отдельного автоматизированного harness с двумя независимыми Android-процессами; hosted CI пока не запускался. |
| R5-03 | Закрыт с ограничением | process death/rotation/API31/36; stage5 audit и текущий debug process smoke | TalkBack/Scanner ограничения сохраняются из R4-01. |
| R5-04 | Закрыт по локальной конфигурации | workflow включает Python, coverage, lint, release verify, API31/36 instrumentation и smoke | GitHub Actions workflow должен быть выполнен на PR для release SHA; это пока блокирует публикацию. |

## Этап 6 и согласованный объём этапа 7

| ID / предложение | Статус | Подтверждение | Блокер/граница |
|---|---|---|---|
| R6-01 Документация | В работе; основные файлы синхронизируются этим изменением | README, CHANGELOG, `docs/releases/2.4.0.md`, PLAN, RELEASE | Финальный статус публикации, SHA и опубликованная ссылка могут добавляться только после gate. |
| R6-02 История комнат | Реализовано; полный retention без автоматического вытеснения добавлен в этом follow-up | `MessageStore.kt`, `MessageStoreTest`, `MultiRoomHistoryTest`, `HistoryPersistence`; отдельный encrypted file на комнату, lazy migration при совпадении roomId, все комнаты/сообщения/фото до явной очистки | Требует полного повторного CI и приёмки на новом SHA; неограниченный локальный объём зависит от свободного места и памяти устройства. |
| R6-02 RU/EN | Реализовано; ресурсный parity и locale tests | `values/strings.xml`, `values-en/strings.xml`, `locales_config.xml`, `LocaleResourcesTest`, `tools/check_locales.py` | Автоматическая проверка закрывает ресурсы/placeholders; ручной лингвистический review остаётся ограничением. |
| R6-02 диагностика/версия | Локальные логи; запрос запускается только кнопкой Settings; telemetry inventory пуст; rate-limit теперь корректно классифицируется | `DiagnosticsLog`, `GithubReleaseCheckerTest`; e5eaeaa API36 показал корректное сообщение при 403 | Успешный API ответ на e5eaeaa не получен из-за GitHub HTTP 403 rate limit; доступность при снятии ограничения не повторно проверена. |
| R6-02 Baseline Profile | Локально сгенерирован на `TrainChat_API36b` | `app/src/release/generated/baselineProfiles/baseline-prof.txt`, 15 851 rules | `startup profile` не генерируется текущими macro tests; AndroidX runner пропускает coldStartup при profile generation. |
| R6-02 AAB/Data Safety | AAB production-подписан локально; Data Safety draft создан | `docs/privacy/data-safety-2.4.0.md`, предварительный bundle build | Требуется повтор чистой сборки и проверка финального dependency/data flow; отправки в Play нет и не будет без отдельного решения. |
| Multi-peer 3+ | Отложено по решению пользователя | PLAN §10: текущее поведение и предел сохранены | Расширение/отдельная приёмка 3+ устройств не входит в 2.4.0. |
| R6-03 Финальный кандидат | APK/AAB из `e5eaeaa` superseded; production rebuild после retention-изменений ожидает чистой фиксации | Новый локальный APK потребуется сверить verifier'ом, сертификатом и bundletool с последующим release smoke API31/36 | Релизного кандидата на текущий код ещё нет. |
| R6-04 Финальная приёмка | Автоматическая часть follow-up пройдена; ручная матрица частична | Unit/Robolectric 505/505; instrumentation 16/16 на API31 и 16/16 на API36; Python 14/14; locale parity; JaCoCo 27,61%; lint/ktlint/detekt; process-death debug API31/36; baseline profile regenerated; benchmark прошёл на API36 | В полном U/C/P/M/N/L сценарии ещё не повторены upgrade с seeded history, QR camera, Wi-Fi/hotspot/reconnect/approval, chat/photo/reactions/edits, player/background/notifications, ru/en на установленном production APK и длинная сессия. Gate не пройден. |
| R6-05 CI/тег/GitHub Release | Не выполнено | remote ветка `plan/2.4-acceptance` существует; GitHub authentication доступна через локальный Git credential helper | PR и hosted CI ещё не созданы/запущены; merge, тег и Release отсутствуют. |
| R6-06 Архив | Предыдущий локальный архив кандидата superseded | В dist есть APK 2.3.3 и архив кандидата от старого кода | После прохождения gates собрать новый финальный архив APK/AAB, mapping, аудита/evidence и APK 2.3.3 без ключей/паролей. |

## Оставшиеся обязательные работы до завершения этапа 6

1. Зафиксировать все изменения в чистом SHA; затем запустить полный CI и все локальные gates на этом SHA.
2. Собрать APK/AAB с production signing из этого чистого SHA; повторно сверить сертификат, манифест, permissions, `debuggable`, `allowBackup`, SHA и размер; проверить package/version внутри AAB.
3. На одном финальном APK повторить всю матрицу `U-01…U-03`, `C-01…C-04`, `P-01/P-02`, `M-01`, `N-01`, `L-01`, rotation и process death на API31/36. Повторить миграцию/изоляцию/удаление per-room history и ru/en.
4. Сохранить ограничения (TalkBack/Scanner, физические устройства, отдельный process harness) и фактически недоступные сценарии как `ограничено`, не как `пройдено`.
5. Только если gate закрыт на том же SHA: merge в master по правилам проекта, поставить `v2.4.0`, создать GitHub Release, скачать APK, сверить SHA и проверить установку поверх 2.3.3. Play не отправлять.
6. Создать локальный архив APK, AAB, mapping, отчёта/evidence и исходного APK 2.3.3; ключи и пароли исключить.

**Итог аудита:** этапы 0–5 закрыты по историческим критериям с явными ограничениями. Одобренный объём 2.4.0 реализован; локальные автоматические gates прошли на follow-up-изменениях, однако они пока не зафиксированы чистым SHA. Новый production APK/AAB, полная ручная матрица, PR/hosted CI, merge и финальный архив остаются обязательными. До их прохождения `v2.4.0` и GitHub Release создавать нельзя. Play submission не входит в выпуск.

## Дополнение от 16.12.2026: `8995b5f`, `b7d8b84` и финальный кандидат

После предыдущего аудита в ветку `plan/2.4-acceptance` добавлены коммиты `8995b5f` (retention без автоматического вытеснения, тесты, baseline profile) и `b7d8b84` (исправление текста ручной проверки версии на «Latest version on GitHub (%1$s)» и вынос эмуляторного CI-шага в `.github/scripts/android-acceptance-ci.sh`). HEAD `b7d8b84f0ce5ef1c61f1cd6ebf3563e854f4495d` совпадает с head PR #6 и отправлен в `origin/plan/2.4-acceptance`; рабочее дерево чистое. `origin/master` по-прежнему на `49e9580`; тег `v2.4.0` и GitHub Release отсутствуют.

| Пункт | Состояние на 16.12.2026 | Доказательство / ограничение |
|---|---|---|
| `8995b5f` | Локальный кандидат: APK `208cec8d806ffbfcaeb832f53aab988a9a79c54c830ed9aad88317a6e8e32c37`, AAB `caed946a576ddc3a98b07a77e1687dfbc45300399cecbb494fb02d1f4713eeb9` | Локальная заметка кандидата (не в репозитории; удалена при очистке 2.4.1); устарел после `b7d8b84` |
| `b7d8b84` / `afe163b` | Python 14/14; locale parity; JVM 505/505 (0 failures/errors/skipped); JaCoCo 27,61% (gate 25%); lint/ktlint/detekt; instrumentation 16/16 на API 31 и 16/16 на API 36; process-death smoke на API 31/36; release smoke и upgrade поверх 2.3.3 на API 31/36 | Локальный прогон 16.12.2026; [`2026-12-16-final-candidate/README.md`](evidence/2026-12-16-final-candidate/README.md) |
| Hosted CI | На `586e1d0` (PR #6): workflow **CI — Success** на 16.12.2026: `build` (unit/coverage, lint, ktlint, detekt, assemble debug/release + release verify), `instrumentation (31)` и `instrumentation (36)` (включая `generateBaselineProfile`, benchmark и release smoke) прошли; Dependency Review прошёл | [`actions/runs/49639950751`](https://github.com/LastBan-D/TrainChat/actions/runs/49639950751). Единственный красный workflow — **CodeQL**: `Kotlin version 2.5.0 is too recent. CodeQL currently supports versions below 2.4.30` (внешний блокер github/codeql#23167, не ошибка кода). Для прохождения CI в `586e1d0` добавлен checksum `kotlinx-serialization-bom:1.7.3` в `gradle/verification-metadata.xml` (без него `:baselineprofile:connectedNonMinifiedReleaseAndroidTest` падал на dependency verification) |
| Ручная приёмка | Не выполнена полностью | Подтверждены только переключение RU/EN главного экрана и ответ GitHub (2.3.3) на `8995b5f`; на финальном APK матрица U/C/P/M/N/L, QR-камера, Wi-Fi/hotspot/reconnect/approval, upgrade с заполненной историей, длинная сессия и полный RU/EN не пройдены |
| R6-01 / R6-02 | Закрыты по документам и автоматике | Этот документ, `PLAN.md`, `CHANGELOG.md`, `README.md`, `docs/releases/2.4.0.md`, `RELEASE.md` синхронизированы; лингвистический обзор RU/EN вручную не проводился |
| R6-03 | Локальный кандидат из чистого SHA `1e1d463`; APK `7546850c…`, AAB `831d9e0a…`; verifier, jarsigner, bundletool, release smoke API 31/36; hosted CI пройден на `586e1d0` | [`2026-12-16-final-candidate/README.md`](evidence/2026-12-16-final-candidate/README.md). Нужна ручная матрица R6-04; APK/AAB пересобираются только при изменении кода/ресурсов |
| R6-04 | Автоматическая часть пройдена; ручная матрица — нет | Блокер публикации |
| R6-05 | Не выполнено | Нет merge в `master`, тега, Release и проверки скачанного APK поверх 2.3.3 |
| R6-06 | Не выполнено | Финальный архив APK/AAB/mapping/evidence/2.3.3 будет собран после кандидата; ключи и пароли не включаются |

**Итог дополнения:** финальный кандидат и автоматические gates подготовлены локально, документация синхронизирована. Публикация остаётся заблокированной до hosted CI на финальном SHA, полной ручной матрицы на финальном APK, merge/тега/Release и финального архива.

### Финальный локальный кандидат (16.12.2026)

| Артефакт | SHA-256 | Размер | Проверка |
|---|---|---:|---|
| APK из `1e1d463` | `7546850cb5b4a5331b8d9715a414870e104f17245bc21e5a16478d557bed7efa` | 6 842 259 bytes | `verify-release-apk.sh`: `dev.trainchat`, 2.4.0/36, minSdk 31, v3, CN=TrainChat, cert SHA совпал, 16 permissions, no `WAKE_LOCK`; установлен поверх 2.3.3 на API 31/36, запуск `Status: ok`, process-death smoke пройден |
| AAB из `1e1d463` | `831d9e0af7d0b315bdfa04411803faa2687d63e07af036f8ee1d63f6dc61bc40` | 9 112 068 bytes | `jarsigner -verify` exit 0, `bundletool validate` успешно, manifest `dev.trainchat` / 2.4.0 / 36, production-сертификат; внутри есть R8 mapping и baseline profile |

Код `1e1d463` идентичен `b7d8b84` (различия только в документации и `gradle/verification-metadata.xml`), поэтому все локальные прогоны `b7d8b84` относятся к тому же коду. Предыдущая сборка из `afe163b` (`8edb0813…`) имела тот же размер и состав и отличалась только `META-INF/version-control-info.textproto` (AGP встраивает SHA коммита). Доказательства: [`2026-12-16-final-candidate/README.md`](evidence/2026-12-16-final-candidate/README.md).

**Решение владельца от 16.12.2026:** ручные проверки полностью исключены из релизного gate; приёмка и публикация выполняются автономно. Закрытие этапа 6 подтверждается автоматическими тестами (JVM/Robolectric 505/505, instrumentation 16/16 на API 31 и 36, Python 14/14, coverage 27,61%, lint/ktlint/detekt), debug/release process-death smoke, release smoke с обновлением поверх 2.3.3 и hosted CI (`586e1d0`: build, instrumentation 31/36 с baseline profile/benchmark/release smoke, Dependency Review — успешно; CodeQL — внешнее ограничение Kotlin 2.5.0). Не покрытые автоматикой области (физические устройства/OEM, QR-камера, реальный Wi-Fi/hotspot, TalkBack) остаются задокументированными границами проверок, а не блокерами.

**Порядок завершения этапа 6 (автономно):**

1. ~~Hosted CI (build, instrumentation 31/36, dependency-review) на SHA PR #6~~ — выполнено на `586e1d0`.
2. ~~Автоматическая приёмка кандидата~~ — выполнена на коде `b7d8b84`/`1e1d463` (см. таблицу выше).
3. Merge PR #6 в `master`, тег `v2.4.0` на проверенный SHA, GitHub Release с принятым APK, скачивание и сверка SHA опубликованного APK, установка поверх 2.3.3 с автоматической проверкой запуска.
4. Финальный архив (APK/AAB, R8 mapping, этот аудит, evidence и APK 2.3.3) без ключей и паролей.

### Публикация 2.4.0 (16.12.2026)

| Событие | Факт |
|---|---|
| Merge PR #6 | Выполнен через GitHub: `master` = `e0f7b676372311be53feb57d53056a632c7b01e5` (merge-коммит PR #6) |
| Тег | `v2.4.0` на `e0f7b67`, запушен в `origin` |
| GitHub Release | Опубликован: https://github.com/LastBan-D/TrainChat/releases/tag/v2.4.0 (Latest), вложение `TrainChat-2.4.0-release.apk` |
| Сборка из `master` | APK SHA-256 `c07f8a9c0a11b0a43c365c35cc9d561fd456a7d565aae3e00b1eabb8e3daa0ce` (6 842 259 bytes); AAB SHA-256 `23030ab761186471bb5b2d20251083be68027b1065477e51eebc597ab7f75d7d` (9 112 067 bytes); verifier/jarsigner/bundletool/сертификат CN=TrainChat прошли |
| Скачанный published APK | `curl` из GitHub Release: SHA-256 совпал (`c07f8a9c…`), 6 842 259 bytes; asset SHA-256 на странице Release совпал |
| Установка поверх 2.3.3 | Оба AVD (`TrainChat_API31`, `TrainChat_API36b`): с чистой установки 2.3.3 → `adb install -r` published APK → `versionCode=36`, `versionName=2.4.0`, холодный запуск `Status: ok`, process-death smoke пройден |
| Hosted CI | PR #6 на `0bce440`: `CI` — Success (build, instrumentation 31/36 с baselineprofile, benchmark и release smoke), Dependency Review — pass; CodeQL — внешнее ограничение Kotlin 2.5.0 (github/codeql#23167) |
| Архив | `dist/TrainChat-2.4.0-release-archive.zip`: APK, AAB, R8 mapping, итоговый аудит/evidence, Data Safety draft, APK 2.3.3; без ключей и паролей |
| Play | AAB не отправлялся; решение о Play-загрузке остаётся отдельным |

**Итог этапа 6:** закрыт 16.12.2026. Все автоматические и релизные gate выполнены; ручные проверки исключены владельцем. Ограничения покрытия (физические устройства/OEM, QR-камера, реальный Wi-Fi/hotspot, TalkBack, CodeQL) задокументированы как границы автоматических проверок.
