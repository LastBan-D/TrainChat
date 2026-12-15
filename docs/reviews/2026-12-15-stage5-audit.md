# Аудит закрытия этапа 5 — 15.12.2026

## Итог

**Этап 5 закрыт по проверкам и свидетельствам ниже.** Добавлены unit/Robolectric-тесты для уведомлений, быстрого ответа, координатора уведомлений, foreground-сервиса, URI grants и сжатия изображения; усилены проверки process death, поворота и управления PlaybackService. CI теперь требует минимум 25% line coverage, запускает Python-проверки, проверку release APK, instrumentation на API 31/36 и process-death smoke; ветка API 36 собирает, проверяет, устанавливает и запускает release APK с одноразовым ключом.

| Проверка | Результат |
|---|---|
| Unit/Robolectric | 493 теста, 0 failures, 0 errors, 0 skipped |
| Instrumented | 13 тестов на API 31 и 13 на API 36, без ошибок |
| Python | 12/12 |
| JaCoCo unit line coverage | 27,47%; CI порог 25% |
| lint / detekt / ktlint | успешно |
| Process-death smoke | API 31 и API 36: приложение возвращается на Home без пустого чата |
| Release smoke | release APK 2.4.0/versionCode 36 собран, проверен, установлен и запущен на чистом API 36 AVD |

## Изменения

- Уведомления: unit-тесты ChatNotifier, ReplyReceiver и ChatNotificationCoordinator; логика текстового ответа и dispatch вынесена в проверяемые функции.
- Foreground service: проверены старт/стоп/отказ старта `ChatSyncService`; переход сервиса к запуску или остановке вынесен в небольшой helper.
- Playback: instrumented-тест запуска PlaybackService, публикации MediaSession и освобождения плеера; проверено повторное использование и явное освобождение PlaybackController. Отдельные unit-тесты покрывают host/guest policy для seek и завершения фильма в `PlaybackSyncBridge`.
- Фото и picker: проверены сжатие изображения и безопасное освобождение отозванного/устаревшего persistable URI grant.
- Интеграция чата: `VirtualPhonesIntegrationTest` дополнен проверкой якоря PlaybackSync/seek между виртуальными ролями; сохраняются проверки текста, фото и reconnect.
- Android UI: добавлены поворот Home в landscape и установка/снятие FLAG_SECURE на экране Join; process-death smoke запускает debug-приложение заново и проверяет Home через UI hierarchy.
- CI: `tools/check_coverage.py` fail-closed читает JaCoCo XML; его порог проверяется unit-тестами. Workflow также выполняет release install/launch smoke на API 36.

## R5-02 — эмуляторы, host/guest и release

Двухустройственный host/guest сценарий (текст, фото, reconnect, playback seek) документирован в [аудите этапа 3](2026-12-15-stage3-audit.md); протокольные сценарии текст/фото/seek/reconnect дополнительно автоматизированы в `VirtualPhonesIntegrationTest`. В этапе 5 release-путь повторно прошёл на чистом API 36 AVD. Верифицированный APK подписан одноразовым локальным CI-ключом, а не ключом публикации:

- SHA-256 APK: `623940f8c2eecbce3a65fda97a28e2bce64cdc5dab31599abd30aef3e33ea173`.
- Сертификат CI: `df5406874e76ff18ab6a227c66560a319ca7a06df16cc6a7bd87a5703ba06c53`.
- Размер: 6 805 083 байта; версия 2.4.0, versionCode 36, minSdk 31; разрешение WAKE_LOCK отсутствует.

**Ограничение:** отдельный инструментированный harness с двумя независимыми Android-процессами не оставлен в проекте. Экспериментальный debug-сервис зависал при записи playback anchor в TCP-сессию и давал нестабильный результат; проверка остановлена, экспериментальный код удалён. Поэтому R5-02 опирается на реальную двух-AVD ручную приёмку этапа 3 и существующий протокольный integration-тест, а не на новый отдельный cross-process test runner. Hosted GitHub Actions workflow в этом аудите не запускался; CI gate реализован в workflow и его Gradle/Python/release шаги проверены локально.

## R5-03 — восстановление, адаптивность и доступность

- На API 31/36 force-stop/relaunch smoke подтвердил, что debug-приложение возвращается на Home и не открывает пустой чат.
- Instrumented UI suite содержит проверку landscape-поворота и завершился 13/13 на каждой версии Android.
- Семантические accessibility/контраст-проверки и UI hierarchy описаны в [аудите этапа 4](2026-12-15-stage4-audit.md). Accessibility Scanner и ручная проверка озвучивания TalkBack не выполнялись; ограничение остаётся явным.

## R5-04 — CI

Workflow обязателен для push в `master`/`feature/**` и pull request. Он валит сборку при отсутствующем/невалидном JaCoCo XML или покрытии ниже порога (25% на момент этапа 5; с 2.4.1 — 27%), при ошибках Python, lint, ktlint, detekt, release verify, API 31/36 instrumentation, process-death smoke, а также при неуспешной release-сборке/установке/запуске. Настоящий signing key для проверки не используется.

## Артефакты и вывод

Полные JUnit XML/HTML, два instrumentation report, JaCoCo XML и lint SARIF сохранены в [evidence/2026-12-15-stage5](evidence/2026-12-15-stage5/). Python/Gradle- и release smoke-логи остаются локальными: `.gitignore` исключает `*.log`, поэтому в чистый клон они не входят. Временные ключ и `keystore.properties` находились в игнорируемом `app/build/stage5-smoke`; в репозиторий не добавлялись.

Проверки закрывают R5-01…R5-04 с ограничением по автоматизации R5-02, указанным выше. Официальный релиз и публикация не выполнялись; это задачи этапа 6. `git diff --check` выполнен после оформления отчёта.
