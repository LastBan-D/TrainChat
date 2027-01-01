---
name: trainchat-verify
description: Select and run TrainChat regression checks for Android code, Russian and English resources, or repository tooling. Use for development and debug verification. Use trainchat-release-acceptance for signed release candidates.
---

# Verify TrainChat changes

Run from the repository root. Read [SETUP.md](../../../SETUP.md) for the Windows toolchain and [CONTRIBUTING.md](../../../CONTRIBUTING.md#build-tests-and-lint) for the full pre-commit suite. Check the diff and use the smallest tests that cover the changed user behavior, then run broader checks when the change crosses package boundaries or the task calls for them.

| Change | Verification |
| --- | --- |
| Kotlin logic or Compose state | Start with `./gradlew.bat :app:testDebugUnitTest --tests 'dev.trainchat.<package>.<TestClass>'`, using a real class under `app/src/test`. Run the full JVM/Robolectric suite for cross-package behavior. |
| Resources or user-visible labels | Run `python tools/check_locales.py`. Check the affected Compose screen or notification in Russian and English when rendering or formatting changes. |
| Python tooling or package boundaries | Run `python -m unittest discover -s tools`. The suite covers release-report validation, locale rules, and Android package boundaries. |
| History persistence, paging, or migration | Exercise the affected repository tests and released-history instrumentation. Verify room isolation and compare messages and photos after reopening. For migration or recovery changes, verify preservation of the old source on failure and successful retry. Use `LargeHistoryMeasurementTest` for storage budgets. |
| BLE, pairing, playback sync, notifications, or process lifecycle | Exercise JVM integration or policy tests where available. Use debug instrumentation on API 31 and 36 for Android behavior, and follow the [two-AVD plan](../../../docs/ble-emulators.md) for cross-device scenarios. Report the last confirmed Bluetooth stage. |

For application code, use `./gradlew.bat :app:lintDebug`, `:app:ktlintCheck`, `:app:detekt`, and `:app:assembleDebug` as applicable. Run the wrapper for each task. Build the instrumentation APK with `./gradlew.bat :app:assembleDebug :app:assembleDebugAndroidTest`. Use `adb devices -l` to identify devices and `adb -s <serial>` to target each one. The [CI workflow](../../../.github/workflows/ci.yml) and [acceptance script](../../../.github/scripts/android-acceptance-ci.sh) show the project's instrumentation runner and APK locations. Android CLI can inspect emulator UI state and capture screenshots when useful.

For device runs, record the API and device role, test class or user flow, and observed result. Check the instrumentation test summary as well as the shell exit code. For failures, retain the first actionable assertion or log excerpt. Use the Gradle test XML and focused `adb logcat` excerpts for diagnosis. Report any checks that could not run and which device behaviors remain unverified. Keep debug evidence labeled as debug when reporting release status.
