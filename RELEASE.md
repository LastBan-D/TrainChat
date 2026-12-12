# Порядок выпуска TrainChat

Активный план — [PLAN-2026-12-13.md](PLAN-2026-12-13.md).
Здесь —
рабочий чек-лист без скриптов из `C:\Temp`. Команды — PowerShell, из корня
репозитория; в PowerShell 5.1 `&&` не работает, задачи Gradle — по одной.

## 0. Подготовка

- `keystore.properties` и `trainchat-release.jks` лежат вне git; перед
  тегом убедиться, что копия ключа существует и открывается:
  `& "$env:JAVA_HOME\bin\keytool.exe" -list -v -keystore trainchat-release.jks`.
- Версия в `app/build.gradle.kts` (`versionCode`/`versionName`) поднята
  отдельным коммитом до сборки.
- Рабочее дерево чистое: `git status --short`.
- Зависимости зафиксированы: `app/gradle.lockfile`,
  `settings-gradle.lockfile`, `gradle/verification-metadata.xml`. При
  изменении зависимостей обновить их в том же коммите:
  `.\gradlew.bat :app:dependencies --write-locks` и
  `.\gradlew.bat --write-verification-metadata sha256 help`, иначе
  сборка на чистой машине падает на lock/verification.

## 1. Без телефонов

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
- `sdkDependencies.txt` — ожидаемые версии ключевых библиотек
  (coroutines 1.11.0);
- `apksigner verify --verbose --min-sdk-version 24` — v2 + v3, сертификат
  `CN=TrainChat` (при minSdk 31 из манифеста apksigner сообщает только об
  используемой v3 — это не отсутствие v2);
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

```powershell
Copy-Item app\build\outputs\apk\release\app-release.apk dist\TrainChat-<версия>-release.apk
git checkout master
git merge --ff-only feature/<версия>
git tag v<версия>
git push origin master
git push origin v<версия>
```

- GitHub Release: приложить APK из `dist/`, тело — из `docs/releases/<версия>.md`
  без SHA, versionCode и числа тестов.
- После релиза: README «<версия> — текущий», запись в `CHANGELOG.md`, план
  отмечен как выпущенный.

## 4. Откат

- До тега: `git revert` проблемного коммита, пересборка и повторный прогон.
- После тега: новый патч-релиз, тег не переставлять; историю не
  переписывать.
