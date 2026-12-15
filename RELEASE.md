# Порядок выпуска TrainChat

Условия выпуска и подготовка материалов описаны в [едином плане, разделы G4 и D4](PLAN.md).
Здесь — рабочий чек-лист без скриптов из `C:\Temp`. Команды — PowerShell, из корня
репозитория; в PowerShell 5.1 `&&` не работает, задачи Gradle — по одной.
Выпуск делается из проверенного коммита `master` после принятия PR: тег
ставится на этот коммит, отдельная релизная ветка не создаётся.

## Целевой выпуск

- TrainChat **2.4.0**, `versionCode 36`, minSdk/API 31; проверочная матрица — AVD API 31 и 36.
- Канал распространения — GitHub Release после прохождения всех gates. Отправка AAB в Google Play в этот выпуск не входит и требует отдельного решения.
- Согласованный объём и ограничения: раздельная зашифрованная история комнат, полный RU/EN ресурсный набор, локальная диагностика, ручная GitHub-проверка версии без телеметрии, актуальный Baseline Profile; расширение multi-peer 3+ отложено.
- Актуальный статус, аудит R0–R5 и незакрытые gates: [полный аудит](docs/reviews/2026-12-15-full-plan-audit.md). До закрытия gate запрещено ставить тег или создавать Release.

## 0. Подготовка

- `keystore.properties` и `trainchat-release.jks` лежат вне каталога проекта,
  в `%USERPROFILE%\.trainchat\secrets\` (Windows) или
  `~/.trainchat/secrets/`. ACL каталога ограничен владельцем. Перед тегом
  убедиться, что копия ключа существует и открывается; вводить пароль
  интерактивно, не добавлять его в командную строку или отчёт.
- Версия в `app/build.gradle.kts` (`versionCode`/`versionName`) поднята
  отдельным коммитом до сборки.
- Рабочее дерево чистое: `git status --short`.
- Зависимости модуля приложения зафиксированы в `app/gradle.lockfile`.
  Контрольные суммы артефактов хранятся в `gradle/verification-metadata.xml`.
  Служебный `settings-gradle.lockfile` фиксирует разрешение каталога версий
  для настроек; он тоже под контролем версий.
  При изменении зависимостей обновить файлы в том же коммите:
  `.\gradlew.bat :app:dependencies --write-locks`,
  `.\gradlew.bat --write-locks help` и
  `.\gradlew.bat --write-verification-metadata sha256 help`, иначе
  сборка на чистой машине падает на lock/verification.
  После команд проверить `git diff --stat` и `git diff` по трём файлам:
  в lockfile не должно появиться лишних конфигураций, в
  `verification-metadata.xml` — только артефакты, которые действительно
  изменились. `verify-metadata=true`, `verify-signatures=false`; подписи
  зависимостей остаются отдельной задачей G6.
  CI проверяет разрешение плагинов скриптом
  `.github/scripts/check-gradle-resolution.sh`, а lock-файлы участвуют в
  `build`, `testDebugUnitTest`, `lintDebug` и `assembleRelease`. Отдельного
  job, сравнивающего lock-файлы с базой, нет — diff смотрите локально.

## 1. Без телефонов

Сначала убедитесь, что PR в `master` прошёл обязательные проверки
(`build`, `instrumentation (31)`, `instrumentation (36)`,
`dependency-review`) на том же SHA, который будет тегироваться. Результат
CodeQL записывается отдельно: внешний блокер Kotlin 2.5.0 описан в G5
плана и не отменяет обязательные проверки.

```powershell
.\gradlew.bat :app:testDebugUnitTest
.\gradlew.bat :app:lintDebug
.\gradlew.bat :app:ktlintCheck
.\gradlew.bat :app:detekt
.\gradlew.bat :app:assembleRelease
.\gradlew.bat :app:bundleRelease
```

Проверить:

- тесты: 0 failures/errors; число не меньше зафиксированного в плане;
- lint: 0 errors, предупреждений не больше зафиксированного;
- Проверить версии ключевых библиотек в
  `app/build/outputs/sdk-dependencies/release/sdkDependencies.txt`.
- Проверить APK скриптом (подпись v3, `CN=TrainChat` и SHA-256 сертификата,
  `versionCode`/`versionName`, `minSdk=31`, `debuggable=false`,
  `allowBackup=false`, ровно 16 разрешений без `WAKE_LOCK`, SHA-256 и размер):

```powershell
& "$env:ProgramFiles\Git\bin\bash.exe" .github/scripts/verify-release-apk.sh app/build/outputs/apk/release/app-release.apk `
  --version-code 36 --version-name 2.4.0 `
  --cert-sha256 57924ea72ad0e2a935d0d7928acc9275f1c3e767f8c0600db5e0418ff1cb7d9d
```

- SHA-256 и размер APK записать в план.
- Убедиться, что AAB создан для `dev.trainchat`, версии 2.4.0 / 36, подписан тем же production-сертификатом и проходит `jarsigner -verify`. Записать его SHA-256 и размер; проверить наличие base manifest/dex и R8 mapping metadata. Отдельно сохранить `app/build/outputs/mapping/release/mapping.txt`.
- Подготовить [Data Safety draft](docs/privacy/data-safety-2.4.0.md) по фактическому dependency graph и сетевым потокам. Это материал подготовки, не отметка формы Play Console.

## 2. Два эмулятора

- Подготовить эмуляторы API 31 и 36 в общей виртуальной сети.
- Установить подписанный кандидат поверх предыдущей версии, затем пройти
  [матрицу G4](PLAN.md#g4).
- Тег ставится после полного прогона матрицы. В отчёте указать имена AVD,
  API, роли, параметры виртуальной сети и результат каждого сценария.
- Повторить миграцию/изоляцию/очистку комнат, RU/EN, ручную проверку GitHub версии, отсутствие фоновых telemetry запросов, process death и установку AAB на соответствие package/version/signature. QR-камера, если не работает в AVD, отмечается ограничением и сама по себе не считается пройденной.

## 3. Публикация

- Подготовить `docs/releases/<версия>.md`, запись в `CHANGELOG.md` и ссылку
  на текущую версию в README до тега. Повторить проверки для итогового коммита.
- Скопировать APK, поставить тег на проверенный коммит `master` и отправить
  только тег. Ветку `master` не переписывать и не сливать локально.

```powershell
# $sha — коммит master, принятый через PR и проверенный в CI на этом же SHA.
Copy-Item app\build\outputs\apk\release\app-release.apk dist\TrainChat-<версия>-release.apk
git fetch origin
git checkout --detach $sha
git tag v<версия> $sha
git push origin v<версия>
```

Локальный `git merge` релизной ветки не выполняется: в `master` уже лежит
проверенный merge-коммит PR. Тег ставится на SHA, из которого собран
кандидат; при расхождении содержимого сначала повторяется проверка через PR.

- GitHub Release: приложить APK из `dist/`, тело — из `docs/releases/<версия>.md`
  без SHA, versionCode и числа тестов.
- В локальный архив включить подписанный APK/AAB, R8 mapping, полный аудит и evidence, а также APK 2.3.3 для проверки обновления. Не помещать в архив keystore, `keystore.properties` или пароли.
- Google Play не отправлять; решение о Play-загрузке принимается отдельно.
- Отметить факт публикации в плане после проверки GitHub Release.

## 4. Откат

- До тега: `git revert` проблемного коммита, пересборка и повторный прогон.
- После тега: новый патч-релиз, тег не переставлять; историю не
  переписывать.
