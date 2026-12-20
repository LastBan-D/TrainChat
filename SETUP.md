# Development environment

Installed on this PC on 2026-12-07.

## Components and locations

| Component | Path / version |
|---|---|
| Android Studio | `C:\Android\android-studio` (Rabbit 2, 2026.2.2 Patch 3) |
| JDK (JBR) | `C:\Android\android-studio\jbr` — OpenJDK 25.0.4.1 |
| Android SDK | `C:\Android\Sdk` |
| Platform-Tools (adb) | `C:\Android\Sdk\platform-tools` — 37.0.3 |
| Android Platform | `C:\Android\Sdk\platforms\android-37.1` |
| Build-Tools | `C:\Android\Sdk\build-tools\37.0.0` |
| Command-line tools | `C:\Android\Sdk\cmdline-tools\latest` |
| Gradle | `C:\Android\gradle-9.9.3` + project wrapper 9.9.3 |
| Project | `C:\Dev\TrainChat` |
| Git | `C:\Program Files\Git` (2.56) |

## User environment variables

```
JAVA_HOME         = C:\Android\android-studio\jbr
ANDROID_HOME      = C:\Android\Sdk
ANDROID_SDK_ROOT  = C:\Android\Sdk
Path += C:\Android\Sdk\platform-tools
Path += C:\Android\Sdk\cmdline-tools\latest\bin
Path += C:\Android\android-studio\bin
Path += C:\Android\gradle-9.9.3\bin
```

New terminals pick up PATH automatically. In the current OpenCode session, set the variables manually:

```powershell
$env:JAVA_HOME = "C:\Android\android-studio\jbr"
$env:ANDROID_HOME = "C:\Android\Sdk"
```

## Common commands

```powershell
# Build a debug APK
cd C:\Dev\TrainChat
.\gradlew.bat :app:assembleDebug
# APK: app\build\outputs\apk\debug\app-debug.apk

# Tests and lint
.\gradlew.bat :app:testDebugUnitTest --rerun-tasks
.\gradlew.bat :app:lintDebug --rerun-tasks

# Release APK (secrets in %USERPROFILE%\.trainchat\secrets\)
.\gradlew.bat :app:assembleRelease
# APK: app\build\outputs\apk\release\app-release.apk

# Install on a connected phone
adb install -r app\build\outputs\apk\debug\app-debug.apk

# List connected devices
adb devices -l

# App logs
adb logcat --pid=$(adb shell pidof -s dev.trainchat)

# Launch Android Studio
C:\Android\android-studio\bin\studio64.exe
```

## Release signing

By default, Gradle reads `%USERPROFILE%\.trainchat\secrets\keystore.properties`. Keep the JKS keystore and this file outside the project directory; restrict the directory ACL to your account and store offline copies separately. Copy `keystore.properties.example` to the protected directory, set the absolute JKS path in `storeFile`, and fill in the values. To use another location, set `TRAINCHAT_KEYSTORE_PROPERTIES` to the properties file path.

## Notes

- `winget` is unavailable on this system (Windows 11 IoT LTSC), so components were installed from direct archives: Android Studio zip, cmdline-tools, platform-tools, and Gradle.
- E2E runs require two emulators: enable AMD SVM in BIOS, Windows Hypervisor Platform, and install Emulator 36.5+. Full 2.3.2 and 2.3.3 runs passed on two API 36 emulators.
- Physical phones: 2.3.1 was checked on Samsung SM-A566B and Xiaomi 2412DPC0AG (local network, no internet), except scenario 5 (guest disconnect from the notification shade).
- `local.properties` contains `sdk.dir=C:\Android\Sdk` and is not committed.
