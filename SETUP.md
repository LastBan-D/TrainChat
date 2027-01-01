# Development environment

## Required tools

| Component | Version |
|---|---|
| JDK | 21 (CI uses Temurin 21) |
| Android SDK platform | 37.1 |
| Android SDK Build Tools | 37.0.0 |
| Gradle | 9.9.4 through the project wrapper |
| Emulator | 36.5+ with API 31 and 36 system images for instrumentation |
| Python | 3.11 or later for repository checks and release tooling |

Install Android Platform Tools for `adb`. Android Studio or the Android SDK command-line tools can install the SDK components. On Windows, use Git Bash for the APK verifier and FFmpeg with ffprobe, the libx264 encoder and AAC support for synthetic media fixtures.

## Windows environment

Set the paths for your installation in PowerShell. The following example uses Temurin under your user profile.

```powershell
$env:JAVA_HOME = "$env:USERPROFILE\.jdks\temurin-21"
$env:ANDROID_HOME = "C:\Android\Sdk"
$env:Path = "$env:JAVA_HOME\bin;$env:ANDROID_HOME\platform-tools;$env:Path"
java -version
adb version
python --version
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
python -m unittest discover -s tools
python tools/check_locales.py

# Release APK (secrets in %USERPROFILE%\.trainchat\secrets\)
.\gradlew.bat :app:assembleRelease
# APK: app\build\outputs\apk\release\app-release.apk

# Install on a connected phone
adb install -r app\build\outputs\apk\debug\app-debug.apk

# List connected devices
adb devices -l

# Debug app logs after launch
adb logcat --pid=$(adb shell pidof -s dev.trainchat.debug)
```

## BLE test environment

Start with the [two-emulator procedure](docs/ble-emulators.md). On one machine create two distinct Google APIs API 36 AVDs with hardware acceleration, then test API 31 with API 36. Use one debug APK and target every adb operation with `-s`. Verify discovery, secure CoC and application approval separately. The standard instrumentation task installs and removes its own packages, so reinstall the debug APK before a standalone paired run.

For hardware and battery tests see [the device checklist](docs/ble-checks.md). Use a synthetic video and photo as described below.

## Release acceptance environment

The following shared-network instructions apply to preparing historical Wi-Fi baselines. Once both peers use the BLE build, disable Wi-Fi for the offline test. An old Wi-Fi peer cannot reconnect to a BLE peer during a mixed-version upgrade. Record the incompatibility and preserve the original history before upgrading both peers.

- Follow the [AVD and fixture procedure in the current plan](PLAN.md#3-provision-and-run-disposable-avds) for package versions, synthetic media generation, shared-network checks and resumable evidence.
- Start disposable AVDs with API 31 and API 36 Google APIs system images. Use English (United States). Enable shared emulated Wi-Fi only for older builds that require it. Confirm both show a `device` status in `adb devices -l` and record their serials and host/guest roles.
- Before each upgrade order, legacy migration or signed matrix run, start from a clean pair or restore a clean snapshot made before installing TrainChat. The runners check that the production package `dev.trainchat` is absent before starting. Use the same signed APK for all runs against the candidate.
- Prepare a small synthetic PNG or JPEG and two playable local videos with different filenames and contents. Use a shared video long enough for playback and repeated seeks (for example, 60 seconds). Set the fixture paths in PowerShell, adapting these example names to your files.

```powershell
New-Item -ItemType Directory -Force -Path dist | Out-Null
$photo = (Resolve-Path .\dist\fixtures\acceptance-photo.png).Path
$video = (Resolve-Path .\dist\fixtures\shared-video.mp4).Path
$differentVideo = (Resolve-Path .\dist\fixtures\different-video.mp4).Path
```

- Prepare the signed baseline APKs and keep the JSON from each run in `dist`. The [release procedure](RELEASE.md#2-publication) lists the expected APK names, upgrade orders and matrix command. Acceptance thresholds live in [`tools/acceptance_policy.json`](tools/acceptance_policy.json); for future releases the final clean-commit build record is created with `tools/release_build_record.py build` and validated together with the matrix by `tools/release_manifest.py create`. For 2.4.2, R-03 is excluded by the owner decision of 2026-12-23, so no build record or matrix is required; use the simplified tag procedure in [RELEASE.md](RELEASE.md#242-only-tag-procedure-r-03-excluded-owner-decision-2026-12-23).

## Release signing

By default, Gradle reads `%USERPROFILE%\.trainchat\secrets\keystore.properties`. Keep the JKS keystore and this file outside the project directory; restrict the directory ACL to your account and store offline copies separately. Copy `keystore.properties.example` to the protected directory, set the absolute JKS path in `storeFile`, and fill in the values. To use another location, set `TRAINCHAT_KEYSTORE_PROPERTIES` to the properties file path.

## Notes

- For two-emulator end-to-end tests on Windows, enable hardware virtualization and Windows Hypervisor Platform.
- Android Studio can write your local SDK path to the ignored `local.properties` file.
