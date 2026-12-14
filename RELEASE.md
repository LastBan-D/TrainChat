# Порядок выпуска TrainChat

Условия выпуска и подготовка материалов описаны в [едином плане, разделы G4 и D4](PLAN.md).
Здесь — рабочий чек-лист без скриптов из `C:\Temp`. Команды — PowerShell, из корня
репозитория; в PowerShell 5.1 `&&` не работает, задачи Gradle — по одной.
Выпуск делается из проверенного коммита `master` после принятия PR: тег
ставится на этот коммит, отдельная релизная ветка не создаётся.

## 0. Подготовка

- `keystore.properties` и `trainchat-release.jks` лежат вне git; перед
  тегом убедиться, что копия ключа существует и открывается:
  `& "$env:JAVA_HOME\bin\keytool.exe" -list -v -keystore trainchat-release.jks`.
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
```

Проверить:

- тесты: 0 failures/errors; число не меньше зафиксированного в плане;
- lint: 0 errors, предупреждений не больше зафиксированного;
- APK: `aapt2 dump badging` — ожидаемые `versionCode`/`versionName`;
- `aapt2 dump permissions` — 16 `android.permission.*`, без `WAKE_LOCK`
  (служебное `dev.trainchat.DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION` не
  входит);
- Проверить версии ключевых библиотек в
  `app/build/outputs/sdk-dependencies/release/sdkDependencies.txt`.
- Проверить подпись командой
  `apksigner verify --verbose --print-certs --min-sdk-version 31 <apk>`.
  Сертификат должен иметь `CN=TrainChat`. Для этого уровня API apksigner
  может сообщить только об используемой схеме v3.
- SHA-256 и размер записать в план.

## 2. Два устройства

- Те же два устройства (эмуляторы API 31–36 или телефоны) и одна сеть, что
  в предыдущем прогоне.
- Установка поверх предыдущей версии (проверка обновления), затем полный
  набор сценариев из плана.
- Без полного прогона тег не ставится. Запрет писать «на двух телефонах»
  относится к прогонам 2.3.2 и новее: они идут на эмуляторах, и результат
  называется «на двух эмуляторах». Формулировка «на двух телефонах» осталась
  в исторических записях 2.3.1 и раньше, где физические телефоны реально
  участвовали.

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
- Отметить факт публикации в плане после проверки GitHub Release.

## 4. Откат

- До тега: `git revert` проблемного коммита, пересборка и повторный прогон.
- После тега: новый патч-релиз, тег не переставлять; историю не
  переписывать.
