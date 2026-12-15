# Локальный кандидат 2.4.0 из `afe163b`

- Исходный коммит: `afe163bbcf0434ff75e9008691a19216abf7c410`
  (`Sync 2.4.0 documentation with b7d8b84 status and gates`, docs-only поверх
  `b7d8b84f0ce5ef1c61f1cd6ebf3563e854f4495d`; код приложения идентичен `b7d8b84`).
- APK: `app-release.apk`, SHA-256
  `8edb0813253a078dff12c0fdceeb51b186b79a4af4f8da210f39bc2f468b4cfc`,
  6 842 259 bytes.
- AAB: `app-release.aab`, SHA-256
  `1105fc6e2b9525fa0866290a826abef0ce97cf481a33cf172715244d05026c70`,
  9 112 068 bytes.
- Сертификат подписи: CN=TrainChat, SHA-256
  `57924ea72ad0e2a935d0d7928acc9275f1c3e767f8c0600db5e0418ff1cb7d9d`
  (совпадает с 2.3.3 и ожидаемым production-сертификатом).
- R8 mapping: 74 294 214 bytes (в архив кандидата включён как `mapping.txt`).

## Выполненные проверки

| Проверка | Результат |
|---|---|
| `verify-release-apk.sh` | `dev.trainchat`, 2.4.0 / versionCode 36, minSdk 31, v3, сертификат CN=TrainChat, 16 permissions, `WAKE_LOCK` отсутствует, size 6 842 259, SHA-256 совпал |
| `jarsigner -verify` AAB | exit code 0; предупреждения о `JarInputStream` стандартны для подписанного AAB (как в аудите 15.12) |
| `bundletool validate` | успешно |
| `bundletool dump manifest` | `package="dev.trainchat"`, `versionCode="36"`, `versionName="2.4.0"`, compileSdk 37 |
| AAB contents | присутствуют `BUNDLE-METADATA/.../proguard.map`, `baseline.prof`, `dependencies.pb` |
| JVM unit/Robolectric | 505 тестов, 0 failures, 0 errors, 0 skipped (`unit/`) |
| JaCoCo | 27,61% line coverage (gate 25%) (`coverage-report.xml`) |
| Instrumentation | API 31 (`TrainChat_API31`): 16/16; API 36 (`TrainChat_API36b`): 16/16; 0 failures/errors/skipped (`instrumentation/`) |
| Python | 14/14; locale parity пройден |
| lint / ktlint / detekt | успешно |
| Process-death smoke (debug) | API 31 и API 36: приложение вернулось на Home без пустого чата |
| Release smoke (APK `afe163b`) | На обоих AVD установлен `TrainChat-2.3.3-release.apk`, затем `adb install -r` APK 2.4.0; `versionCode=36`, `versionName=2.4.0`; холодный запуск `Status: ok` (API 31 — 1078 ms, API 36 — 551 ms); повторный запуск 1012 ms / 380 ms; crash-буфер пуст |
| Process-death smoke (release `afe163b`) | API 31 и API 36 пройдены (`--package dev.trainchat`) |

## Ограничения

- Полная ручная матрица `U-01…U-03`, `C-01…C-04`, `P-01/P-02`, `M-01`,
  `N-01`, `L-01`, поворот и реакции/правки на этом APK **не выполнялась**.
- Сохранность заполненной истории (сообщения/фото/реакции) при обновлении
  с 2.3.3 проверена только автотестами, не вручную на AVD.
- Камера QR, Wi-Fi/hotspot/reconnect/approval, длинная сессия, полный
  RU/EN-обзор экранов и успешная ручная проверка GitHub на этом APK не
  подтверждены.
- Hosted GitHub Actions на `586e1d0`: CI — Success
  (https://github.com/LastBan-D/TrainChat/actions/runs/49639950751): `build`,
  `instrumentation (31)`, `instrumentation (36)` с `generateBaselineProfile`,
  benchmark и release smoke прошли; Dependency Review прошёл. CodeQL
  по-прежнему падает на внешнем ограничении: Kotlin 2.5.0 не поддерживается
  анализатором (github/codeql#23167). Коммит `586e1d0` меняет только
  `gradle/verification-metadata.xml` (checksum для baselineprofile), код
  приложения идентичен `afe163b`.
- Тег, GitHub Release, merge в `master` и Play-отправка не выполнялись.
