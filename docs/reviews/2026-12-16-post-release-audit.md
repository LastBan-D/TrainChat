# TrainChat — пост-релизный аудит 2.4.0 и подготовка 2.4.1

**Дата:** 16.12.2026
**База:** `master` = `e2162baf069fd69a85dca200d954ad483b2db0e9`
(тег `v2.4.0` = `e0f7b676372311be53feb57d53056a632c7b01e5` не изменялся).
**Область:** код, безопасность, сборка/CI, тесты, документация, репозиторий и
временные файлы. Аудит выполнен после публикации 2.4.0; исправления выпускаются
отдельным PR как **2.4.1 (`versionCode 37`)**.

## Итог

- Critical-находок нет.
- High: **H1** исправлен — pinning ключа хоста терялся при переподключении из
  «Недавних комнат» (в `RoomHistoryEntry` не было `hostSigningKey`). Теперь ключ
  хранится в записи истории и payload, а подтверждённый ключ v5 дополнительно
  закрепляется в `SettingsStore` как fallback для старых записей 2.4.0.
  Добавлены unit- и интеграционный тесты (включая переподключение со старым
  payload без ключа).
- Medium: **M1** исправлен — `RoomParticipants` мог прийти гостю раньше
  `Welcome` и отбрасывался. Хост публикует состав после `Welcome`, гость
  буферизует ранний `RoomParticipants` до `Welcome`; добавлены тесты на оба
  механизма.
- Low:
  - **L1** — `SecureChannel.send` повторно проверяет `state` и ключ под
    `sendMutex`, тест «send после close»;
  - **L2** — `DiagnosticsLog` маскирует IPv6 (включая IPv4-mapped), тест;
  - **L3** — release больше не `profileable`, проверка добавлена в
    `verify-release-apk.sh`;
  - **L4** — системные события чата, уведомления, каналы, foreground-сервис,
    кнопка стопа плеера и ошибки соединения переведены на RU/EN-ресурсы;
    `tools/check_locales.py` теперь ловит захардкоженные русские UI-строки,
    тесты Python 16/16;
  - **L5** — добавлен `baselineprofile/gradle.lockfile`; `verify-tag.yml`
    проверяет production-сертификат опубликованного APK на
    `release: published`; в CI добавлено предупреждение о drift
    `baseline-prof.txt` (профиль зависит от среды эмулятора, поэтому не валит
    job); порог покрытия поднят с 25% до 27% (факт 27,70%);
    CodeQL остаётся внешним ограничением из-за Kotlin 2.5.0
    (github/codeql#23167);
  - **L6** — первое создание/загрузка ключа Keystore у хоста вынесено на
    `Dispatchers.IO`.

## Документация

- `RELEASE.md` переписан под фактическое состояние: 2.4.0 опубликован,
  тег/Release неизменяемы, ручная матрица исключена из gate решением владельца,
  2.4.1 — следующий кандидат.
- `docs/reviews/2026-12-15-full-plan-audit.md`: добавлен баннер об историческом
  статусе основной части; актуальный статус — в разделах о публикации.
- Исправлены битые якоря/ссылки в `README.md`, `RELEASE.md`, `CONTRIBUTING.md`,
  `docs/reviews/2026-12-14-local-regression.md`.
- `CONTRIBUTING.md`: четыре workflow (добавлен `verify-tag.yml`).
- `CHANGELOG.md`: дата 2.4.0 исправлена на 16.12.2026, уточнена строка CodeQL,
  добавлен раздел кандидата 2.4.1.
- `SECURITY.md`: синхронизирован с фактическим pre-auth лимитером.
- `docs/reviews/2026-12-15-stage5-audit.md`: исправлена формулировка о логах
  (они локальные и исключены `.gitignore`); порог покрытия уточнён.
- `docs/releases/2.4.0.md`: уточнено, что AAB включён в локальный архив.

## Очистка

- Удалены из `dist/`: 4 старых candidate-zip, APK 2.3.2, логи/заметки старых
  кандидатов, временные `av.py`/`pair.py`, пустые логи. Сохранены финальные
  `TrainChat-2.4.0-release.apk`, `TrainChat-2.4.0-release-archive.zip`,
  `TrainChat-2.3.3-release.apk`, `v2.4.0-release.md`.
- Удалены `docs/TrainChat-2.3.3-release.apk` (дубликат), `tools/__pycache__`,
  86 локальных `.log` в `docs/reviews`, build-кэши (`app/build`,
  `baselineprofile/build`, `build`, `.gradle`, `.kotlin`).
- Tracked-evidence: удалены 3 сгенерированных coverage XML (~4,8 МБ), 8
  бинарных Gradle-выходов (`*.pb`, `*.bin`), 19 дублирующих прогонов
  `run2…run20`; тяжёлый PNG-скриншот пережат; ссылки/README обновлены.
  История git не переписывалась — тег `v2.4.0` и прошлые коммиты неизменны.
- Удалены временные worktree (`tc-parent`, `trainchat-base`,
  `.codex/.../unify-project-plan`), старые локальные ветки (бэкап уникальных
  веток — `~/Documents/TrainChat-old-branches-2.4.1.bundle`), полностью
  очищено содержимое `C:\Temp\opencode` (1,24 ГБ → 0).
- Бэкап кандидатских заметок и старой копии `HistoryRecoveryTest.kt` —
  `~/Documents/TrainChat-2.4.1-cleanup-backup.zip`.

## Проверки 2.4.1

| Проверка | Результат |
|---|---|
| JVM/Robolectric | 513 тестов, 0 failures/errors/skipped |
| JaCoCo | 27,70% line coverage (CI gate 27%) |
| Python tools | 16/16; locale parity и запрет hardcoded UI-строк |
| lint / ktlint / detekt | успешно |
| `assembleDebug`, `assembleRelease`, `bundleRelease` | успешно; release подписан production-сертификатом |
| `verify-release-apk.sh` (2.4.1/37) | успешно: v3, CN=TrainChat, SHA-256 сертификата совпал, не debuggable, не profileable, allowBackup=false, 16 permissions без `WAKE_LOCK` |
| `jarsigner -verify` AAB | exit 0 |
| `bundletool validate` AAB | exit 0 |
| Instrumentation на AVD API 31/36 | hosted CI на PR #8 и push-прогоне `master` — успешно (16/16 на каждом API, вместе с baseline profile, benchmark и release smoke) |
| Hosted CI | PR #8 (`81c38f2`) и `master` (`6aa610a`, run #43) — **CI Success**; CodeQL — внешнее ограничение Kotlin 2.5.0 (github/codeql#23167) |
| Verify release tag | tag-push `v2.4.1` (#2) и `release: published` (#3, проверка production-сертификата опубликованного APK) — **Success** |

## Публикация 2.4.1 (16.12.2026)

- Тег `v2.4.1` на merge-коммите PR #8
  `6aa610a4059c8bb5866b94ab2dd2dd6e214d2953` (`master`).
- GitHub Release: https://github.com/LastBan-D/TrainChat/releases/tag/v2.4.1
  (Latest), вложение `TrainChat-2.4.1-release.apk`.
- Опубликованный APK: SHA-256
  `4fb6ca9c5260cf90efef0e60be66915568533babaae506ad2e6c74b9c2477008`,
  6 855 851 bytes; скачан из GitHub Release — SHA-256 совпал,
  `verify-release-apk.sh` (2.4.1/37, CN=TrainChat, production-сертификат)
  прошёл.
- AAB: SHA-256
  `e69e9ddfe0766cce05e410e3aeb74e13a5b542c329c3648451051c1db3d39f63`,
  9 114 636 bytes; `jarsigner -verify` и `bundletool validate` — успешно.
- Установка поверх `TrainChat-2.3.3-release.apk` на обоих AVD:
  - `emulator-5556` (`TrainChat_API31`): `versionCode=37`, `versionName=2.4.1`,
    запуск `Status: ok` (1368 ms после 2.3.3, 917 ms после 2.4.1),
    process-death smoke пройден;
  - `emulator-5558` (`TrainChat_API36b`): `versionCode=37`,
    `versionName=2.4.1`, запуск `Status: ok` (1977 ms после 2.3.3, 1054 ms
    после 2.4.1), process-death smoke пройден.
- Финальный архив: `dist/TrainChat-2.4.1-release-archive.zip`.

## Ограничения

- 2.4.1 опубликован; тег `v2.4.0` и его Release остаются неизменными как
  предыдущий релиз.
- Физические/OEM-устройства, реальный Wi-Fi/hotspot, QR-камера, TalkBack и
  полная ручная матрица не проверялись; это задокументированные границы
  автоматической приёмки.
- CodeQL не анализирует Kotlin 2.5.0 (внешний блокер).
