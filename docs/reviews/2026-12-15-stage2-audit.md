# Аудит закрытия этапа 2 — 15.12.2026

## Итог

Этап 2 «Технический фундамент» закрыт. Реализованы R2-01…R2-06. На финальном состоянии пройдены 469 unit-тестов, 20 instrumented-тестов на API 31/36, Python architecture tests, ktlint, detekt и lint без ошибок.

R2-04 закрыт на уровне реализации и проверок StrictMode. Frame timing на API 36 AVD оказался выше кадрового бюджета, поэтому вывод об отсутствии jank не делается; проверка на физических/OEM-устройствах остаётся этапу 3. Официальный выпуск 2.4.0 не менялся: APK в `dist/` устарел, production-кандидата нет. Локальный release verify использовал только временный CI-ключ.

## Результаты по задачам

| ID | Результат и доказательство |
|---|---|
| R2-01 | Экраны получают зависимости через state-holder'ы; AppGraph остаётся composition root. `UiSmokeTest` строит экраны без AppGraph, для Robolectric используется `TestTrainChatApplication`. Проверяется отсутствие ghost-сообщения без выбранной комнаты. Единый `MovieSelectionStore` заменил дублирование выбора фильма. |
| R2-02 | Транспорт разделён на `RoomRouter`, `SignedMessageVerifier`, `ParticipantRoster`; участник хранится неизменяемой моделью, отправки сериализованы отдельными peer-очередями. `DeliveryResult` показывает доставленных и упавших участников; UI отображает ошибку. `closeAll()` отменяет collectors. Unit stress-тест передаёт конкурентные события трём peer'ам и проверяет частичный отказ доставки. |
| R2-03 | Добавлены порты `RoomTransport` и `SessionHistory`; Python guard проверяет отсутствие циклов `chat↔data`, `chat↔connect`, `crypto↔proto`, `di↔notify`. Wire-поля `closeReason` и `SystemEvent.kind` стали typed enum с сохранением неизвестных значений. `ConnectionManager` уменьшен с 647 до 579 строк; политики auth/backoff вынесены и покрыты unit-тестами. |
| R2-04 | Чтение и сохранение медиатеки идут через IO-worker; операции metadata не делают дисковый I/O на Main. Instrumented StrictMode-тест прошёл на API 31 и API 36. Подписывание/Keystore в сетевых путях перенесено с UI-потока на IO; добавлен тест, проверяющий поток выполнения. Diagnostics остаётся Flow-состоянием. AVD frame metrics сохранены, но не используются как оценка физического jank. |
| R2-05 | Java/Kotlin toolchain — 21; CI использует pinned action SHA, Python и release verifier; добавлен verify-tag workflow. Для одноразового keystore CI генерирует случайный пароль на каждый запуск и хранит файлы в runner temp. JaCoCo reports подключены в CI. Baseline Profile сгенерирован в `app/src/release/generated/baselineProfiles/baseline-prof.txt`; cold-start macrobenchmark собирает startup и frame metrics. |
| R2-06 | Добавлены golden-файлы старой, текущей и будущей схем для истории чата и комнат. Legacy/current данные читаются; будущая схема сохраняется без перезаписи; release migration fixtures прошли instrumented-тесты. |

## Проверки

| Проверка | Результат |
|---|---|
| `:app:testDebugUnitTest` | 469 тестов, 0 failures, 0 errors, 0 skipped. В ходе аудита восстановлен удалённый unit-тест жизненного цикла `PlaybackController`; он проходит. |
| `python -m unittest discover -s tools` | 9 тестов, все прошли |
| `:app:createDebugAndroidTestCoverageReport` на API 31 | 10 тестов, 0 failures/errors/skipped; [XML](evidence/2026-12-15-stage2/instrumented-api31.xml), [exit code](evidence/2026-12-15-stage2/instrumented-api31-exit-code.txt) |
| `:app:createDebugAndroidTestCoverageReport` на API 36 | 10 тестов, 0 failures/errors/skipped; [XML](evidence/2026-12-15-stage2/instrumented-api36.xml), [exit code](evidence/2026-12-15-stage2/instrumented-api36-exit-code.txt) |
| `:app:lintDebug` | 0 errors; 39 warnings и 5 hints. Выявленная ранее новая ошибка SuspiciousIndentation устранена. |
| `:app:ktlintCheck`, `:app:detekt` | прошли |
| JaCoCo unit report | 26.9% line coverage (2,739/10,176), 23.6% branch coverage (1,462/6,197). В плане нет минимального порога покрытия. |
| `:baselineprofile:assemble` и `:app:generateBaselineProfile` | прошли; итоговый профиль — 15,546 строк, 1,599,713 байт. |
| `:baselineprofile:connectedBenchmarkReleaseAndroidTest` на API 36 AVD | `coldStartup` прошёл, 5 итераций. `timeToInitialDisplayMs` median 723.2 ms; `frameDurationCpuMs` P90 224.0 ms; `frameOverrunMs` P90 273.0 ms. AndroidX emulator warning подавлен аргументом `suppressErrors=EMULATOR`; [сырой JSON](evidence/2026-12-15-stage2/macrobenchmark-api36-avd.json). |
| `:app:assembleRelease` + `.github/scripts/verify-release-apk.sh` | R8 release APK собран, verifier прошёл: v3 подпись временного CI-сертификата, versionCode 36, versionName 2.4.0, minSdk 31, `allowBackup=false`, 16 разрешений без `WAKE_LOCK`. APK SHA-256: `26e84fef1610b9e68a4f3bb82a00d1e9175d3cd949d2c8ae26a498116717230c`. Это проверка packaging/signing workflow, не production APK. |

## Аудиторские замечания и передача в этап 3

- StrictMode подтверждает отсутствие дисковых операций медиатеки на Main. AVD frame-overrun выше кадрового бюджета; эти данные нельзя считать аппаратной оценкой или доказательством отсутствия jank. Замер и профиль сохранены, проверка frame timing на физическом/OEM-устройстве остаётся частью этапа 3.
- CI workflow настроен на API 31/36 и архивирование coverage, baseline-profile и benchmark outputs. YAML обоих workflow разобран, shell-синтаксис signing steps проверен через `bash -n`; сам GitHub CI в этой работе не запускался.
- Production-сертификат не использовался, тэг `v2.4.0` и публикация не создавались. Production APK требует сборки и полной затронутой матрицы приёмки этапа 3.

Отчёты локальной сборки: `app/build/reports/coverage/`, `app/build/reports/lint-results-debug.html` и `baselineprofile/build/reports/androidTests/connected/`. Сохранённые минимальные результаты instrumented/benchmark находятся в `docs/reviews/evidence/2026-12-15-stage2/`.
