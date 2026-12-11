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

## Частые команды

```powershell
# Собрать debug APK
cd C:\Dev\TrainChat
.\gradlew.bat :app:assembleDebug
# APK: app\build\outputs\apk\debug\app-debug.apk

# Тесты и lint
.\gradlew.bat :app:testDebugUnitTest --rerun-tasks
.\gradlew.bat :app:lintDebug --rerun-tasks

# Release APK (нужен keystore.properties, иначе Gradle упадёт)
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

## Заметки

- `winget` в системе отсутствует (Windows 11 IoT LTSC), поэтому всё ставилось
  прямыми архивами: Android Studio zip, cmdline-tools, platform-tools, Gradle.
- Виртуализация в BIOS выключена, Hypervisor Platform отключён — Android
  Emulator сейчас не запустится. Для тестирования по требованию проекта
  нужны только ПК/эмуляторы: включите AMD SVM в BIOS, Windows Hypervisor
  Platform и установите Emulator 36.5+.
- Физические телефоны: 2.3.1 проверена на Samsung SM-A566B и Xiaomi
  2412DPC0AG (локальная сеть, без интернета), кроме сценария 5
  (отключение из шторки у гостя).
- `local.properties` содержит `sdk.dir=C:\Android\Sdk` и не коммитится.
