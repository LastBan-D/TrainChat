# Окружение разработки

Установлено на этом ПК 7 декабря 2026.

## Что и где

| Компонент | Путь / версия |
|---|---|
| Android Studio | `C:\Android\android-studio` (Rabbit 2, 2026.2.2 Patch 3) |
| JDK (JBR) | `C:\Android\android-studio\jbr` — OpenJDK 25.0.4.1 |
| Android SDK | `C:\Android\Sdk` |
| Platform-Tools (adb) | `C:\Android\Sdk\platform-tools` — 37.0.3 |
| Android Platform | `C:\Android\Sdk\platforms\android-37.1` |
| Build-Tools | `C:\Android\Sdk\build-tools\37.0.0` |
| Command-line tools | `C:\Android\Sdk\cmdline-tools\latest` |
| Gradle | `C:\Android\gradle-9.9.3` + wrapper 9.9.3 в проекте |
| Проект | `C:\Dev\TrainChat` |
| Git | `C:\Program Files\Git` (2.56) |

## Переменные окружения (уровень пользователя)

```
JAVA_HOME         = C:\Android\android-studio\jbr
ANDROID_HOME      = C:\Android\Sdk
ANDROID_SDK_ROOT  = C:\Android\Sdk
Path += C:\Android\Sdk\platform-tools
Path += C:\Android\Sdk\cmdline-tools\latest\bin
Path += C:\Android\android-studio\bin
Path += C:\Android\gradle-9.9.3\bin
```

Новые терминалы подхватят PATH автоматически. В текущей сессии OpenCode
переменные выставляются вручную:

```powershell
$env:JAVA_HOME = "C:\Android\android-studio\jbr"
$env:ANDROID_HOME = "C:\Android\Sdk"
```

## Rust + Slint (ветка `rust-rewrite`)

TrainChat 3.0.0 (`applicationId dev.trainchat.app`) собирается не Gradle-задачами
`:app`, а связкой `cargo-ndk` + Gradle в `android/`.

Требования:

- Rust 1.96+ (edition 2024), цели `aarch64-linux-android` и `x86_64-linux-android`;
- `cargo-ndk` (`cargo install cargo-ndk`);
- Android NDK `30.0.16248370` (required by Slint's Skia 0.157 libc++ ABI);
- Android SDK: platform `android-36`, build-tools `37.0.0`;
- JDK 21 (`JAVA_HOME`). JBR 25 из таблицы выше — исторический Kotlin-стек;
  для Rust-сборки установите JDK 21 (например, Temurin 21) и явно задайте
  `$env:JAVA_HOME = "<путь к JDK 21>"` перед сборкой.

```bash
cargo test --workspace
scripts/build-android.sh debug
# APK: android/app/build/outputs/apk/debug/app-debug.apk
```

Пути переопределяются переменными `ANDROID_HOME`, `ANDROID_NDK_ROOT`,
`JAVA_HOME`, `ANDROID_PLATFORM`, `ANDROID_MIN_SDK`,
`ANDROID_BUILD_TOOLS_VERSION`. Подробнее —
[`docs/rust-rewrite.md`](docs/rust-rewrite.md).

## Частые команды (Kotlin 2.4.x, исторический стек)

Команды `:app` ниже относятся к старому Kotlin-приложению 2.4.x; в ветке
`rust-rewrite` они не используются — см. раздел выше.

```powershell
# Собрать debug APK
cd C:\Dev\TrainChat
.\gradlew.bat :app:assembleDebug
# APK: app\build\outputs\apk\debug\app-debug.apk

# Тесты и lint
.\gradlew.bat :app:testDebugUnitTest --rerun-tasks
.\gradlew.bat :app:lintDebug --rerun-tasks

# Release APK (секреты в %USERPROFILE%\.trainchat\secrets\)
.\gradlew.bat :app:assembleRelease
# APK: app\build\outputs\apk\release\app-release.apk

# Установить на подключённый телефон
adb install -r app\build\outputs\apk\debug\app-debug.apk

# Список подключённых устройств
adb devices -l

# Логи приложения
adb logcat --pid=$(adb shell pidof -s dev.trainchat)

# Запустить Android Studio
C:\Android\android-studio\bin\studio64.exe
```

## Release-подпись (исторический Kotlin-стек 2.4.x)

Gradle читает `%USERPROFILE%\.trainchat\secrets\keystore.properties`
по умолчанию. Хранилище JKS и этот файл держите вне каталога проекта;
ограничьте ACL каталога своей учётной записью и храните офлайн-копии отдельно.
Скопируйте `keystore.properties.example` в защищённый каталог, укажите
абсолютный путь к JKS в `storeFile` и заполните значения. Для другого
расположения задайте `TRAINCHAT_KEYSTORE_PROPERTIES` с путём к properties-файлу.

## Заметки

- `winget` в системе отсутствует (Windows 11 IoT LTSC), поэтому всё ставилось
  прямыми архивами: Android Studio zip, cmdline-tools, platform-tools, Gradle.
- Для прогона E2E нужны два эмулятора: включите AMD SVM в BIOS,
  Windows Hypervisor Platform и установите Emulator 36.5+. На двух
  эмуляторах API 36 отработаны полные прогоны 2.3.2 и 2.3.3.
- Физические телефоны: 2.3.1 проверена на Samsung SM-A566B и Xiaomi
  2412DPC0AG (локальная сеть, без интернета), кроме сценария 5
  (отключение из шторки у гостя).
- `local.properties` содержит `sdk.dir=C:\Android\Sdk` и не коммитится.
