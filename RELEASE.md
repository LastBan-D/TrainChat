# Порядок выпуска TrainChat

Условия выпуска описаны в [PLAN.md](PLAN.md); актуальный статус — в начале
плана. Здесь — рабочий чек-лист. Команды — PowerShell, из корня репозитория;
в PowerShell 5.1 `&&` не работает, задачи Gradle запускаются по одной.

Выпуск делается из проверенного коммита `master` после принятия PR: тег
ставится на этот коммит, отдельная релизная ветка не создаётся.

## Состояние выпуска

- **Последний опубликованный релиз — 2.4.1 (`versionCode 37`).** Тег
  `v2.4.1` указывает на `6aa610a4059c8bb5866b94ab2dd2dd6e214d2953`.
  [GitHub Release 2.4.1](https://github.com/LastBan-D/TrainChat/releases/tag/v2.4.1)

- **2.4.0 опубликован:** тег `v2.4.0` на `e0f7b676372311be53feb57d53056a632c7b01e5`,
  GitHub Release: https://github.com/LastBan-D/TrainChat/releases/tag/v2.4.0.
  Тег и Release неизменяемы; исправления выпускаются новым патчем.
- **Следующий локальный кандидат — 2.4.2 (`versionCode 38`).** Условия
  приёмки и открытые сценарии указаны в [PLAN.md](PLAN.md).
- Решением владельца от 16.12.2026 ручная матрица U/C/P/M/N/L исключена из
  релизного gate: приёмка выполняется автономно автоматическими тестами,
  instrumentation на AVD API 31/36, process-death/release smoke, hosted CI и
  проверкой опубликованного APK. Ограничения автоматизации (физические
  устройства/OEM, реальный Wi-Fi/hotspot, QR-камера, TalkBack, CodeQL)
  фиксируются в отчёте, а не выдаются за ручную проверку.
- Отправка AAB в Google Play в объём выпуска 2.4.0 не входила и требует
  отдельного решения; AAB включается в локальный архив Release.

## 0. Подготовка

- `keystore.properties` и `trainchat-release.jks` лежат вне каталога проекта,
  в `%USERPROFILE%\.trainchat\secrets\` (Windows) или
  `~/.trainchat/secrets/`. ACL каталога ограничен владельцем. Не вводить
  пароль в командную строку, git, логи или отчёт.
- Версия в `app/build.gradle.kts` (`versionCode`/`versionName`) поднята
  отдельным коммитом до сборки; тег `v<версия>` ставится только на
  проверенный merge-коммит `master`.
- Рабочее дерево чистое: `git status --short`.
- Зависимости зафиксированы в `app/gradle.lockfile`,
  `baselineprofile/gradle.lockfile` и `settings-gradle.lockfile`;
  контрольные суммы артефактов — в `gradle/verification-metadata.xml`.
  При изменении зависимостей обновить файлы в том же коммите:
  `.\gradlew.bat :app:dependencies --write-locks`,
  `.\gradlew.bat :baselineprofile:dependencies --write-locks`,
  `.\gradlew.bat --write-locks help` и
  `.\gradlew.bat --write-verification-metadata sha256 help`.
  `verify-metadata=true`, `verify-signatures=false`; подписи зависимостей —
  отдельная задача.

## 1. Проверки до тега

PR в `master` должен пройти проверки сборки, instrumentation и `dependency-review`.
Зафиксировать SHA PR и ссылки на результаты. Отдельно сохранить успешные
`build`, `instrumentation (31)` и `instrumentation (36)` для финального merge-коммита
`master`, на который будет указывать тег. Результат
CodeQL записывается отдельно: внешний блокер Kotlin 2.5.0
(github/codeql#23167) не отменяет обязательные проверки.

```powershell
.\gradlew.bat :app:createDebugUnitTestCoverageReport
python tools/check_coverage.py app/build/reports/coverage/test/debug/report.xml --minimum-line-coverage 27
python tools/check_locales.py
python -m unittest discover -s tools
.\gradlew.bat :app:lintDebug
.\gradlew.bat :app:ktlintCheck
.\gradlew.bat :app:detekt
.\gradlew.bat :app:assembleDebug
.\gradlew.bat :app:assembleRelease
.\gradlew.bat :app:bundleRelease
```

Проверить:

- тесты и Python: 0 failures/errors, число не меньше зафиксированного в плане;
- lint: 0 errors; ktlint/detekt без новых нарушений;
- locale parity и отсутствие захардкоженных русских UI-строк (`check_locales.py`);
- instrumentation на API 31 и API 36, process-death smoke, release smoke и
  обновление поверх предыдущего релиза — в CI и/или локально на AVD;
- APK проверяется скриптом (v3, `CN=TrainChat` и SHA-256 сертификата,
  `versionCode`/`versionName`, `minSdk=31`, не debuggable, не profileable,
  `allowBackup=false`, ровно 16 разрешений без `WAKE_LOCK`, SHA-256 и размер):

```powershell
& "$env:ProgramFiles\Git\bin\bash.exe" .github/scripts/verify-release-apk.sh app/build/outputs/apk/release/app-release.apk `
  --version-code 38 --version-name 2.4.2 `
  --cert-sha256 57924ea72ad0e2a935d0d7928acc9275f1c3e767f8c0600db5e0418ff1cb7d9d
```

- AAB собран для `dev.trainchat`, проверенной версии, подписан тем же
  production-сертификатом, проходит `jarsigner -verify` и
  `bundletool validate`; SHA-256 и размер записать в отчёт. Отдельно
  сохранить `app/build/outputs/mapping/release/mapping.txt`.
- Data Safety draft обновляется по фактическому dependency graph и сетевым
  потокам; это материал подготовки, не отправка формы Play Console.

## 2. Публикация

- Подготовить `docs/releases/<версия>.md`, запись в `CHANGELOG.md`, статус в
  `PLAN.md`/`README.md` до тега. Повторить проверки для итогового коммита.
- На двух чистых англоязычных AVD API 31/36 применить production APK к данным,
  созданным предыдущим подписанным APK. Повторить с другим первым обновляемым
  участником. Скрипт пишет результаты и SHA-256 обоих APK. Дополнить ими
  результаты остальных строк матрицы из плана.

```powershell
python tools/release_acceptance.py --host $hostSerial --guest $guestSerial `
  --baseline dist/TrainChat-2.4.1-release.apk `
  --candidate app/build/outputs/apk/release/app-release.apk `
  --candidate-code 38 --first guest --output dist/2.4.2-upgrade-guest.json
```

- После прохождения gate создать манифест из чистой копии уже проверенного
  merge-коммита `master`. Проверьте, что SHA-256 APK совпадает в JSON
  приёмки и в манифесте. Поместить однострочный JSON в сообщение
  аннотированного тега. Сохранить копию манифеста в архиве.

```powershell
$versionName = '2.4.2'
$versionCode = 38
$certificate = '57924ea72ad0e2a935d0d7928acc9275f1c3e767f8c0600db5e0418ff1cb7d9d'
$apk = 'app/build/outputs/apk/release/app-release.apk'
$manifest = python tools/release_manifest.py create --apk $apk `
  --aab app/build/outputs/bundle/release/app-release.aab `
  --mapping app/build/outputs/mapping/release/mapping.txt `
  --version $versionName --version-code $versionCode --certificate $certificate
if ($LASTEXITCODE -ne 0) { throw 'Не удалось создать манифест' }
Set-Content -LiteralPath dist/accepted-release.json -Value $manifest -Encoding Ascii
git tag -a "v$versionName" -F dist/accepted-release.json
if ($LASTEXITCODE -ne 0) { throw 'Не удалось создать тег' }
python tools/release_manifest.py verify-tag --apk $apk `
  --version $versionName --version-code $versionCode --certificate $certificate
if ($LASTEXITCODE -ne 0) { throw 'Тег и APK не прошли сверку' }
```

- Для публикации отправить этот тег и приложить
  принятый APK под именем `TrainChat-<версия>-release.apk`. Для описания
  GitHub Release использовать `docs/releases/<версия>.md`.
  Workflow `verify-tag.yml` на `release: published` скачивает опубликованный
  APK, сверяет размер и SHA-256 с манифестом аннотированного тега и проверяет
  production-сертификат, версию, пакет, SDK и утверждённый список разрешений.
- Локальный архив: подписанный APK/AAB, R8 mapping, аудит/evidence,
  Data Safety draft и APK предыдущего релиза для проверки обновления. Ключи,
  `keystore.properties` и пароли в архив не включаются.
- Google Play не отправлять без отдельного решения.
- Отметить факт публикации в плане после проверки скачанного из GitHub Release
  APK (SHA-256, установка поверх предыдущей версии, запуск, smoke).

## 3. Откат

- До тега: `git revert` проблемного коммита, пересборка и повторный прогон.
- После тега: новый патч-релиз с новым `versionCode`; тег не переставлять,
  историю не переписывать.
