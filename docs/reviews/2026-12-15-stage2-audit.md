# Stage 2 closing audit - 12/15/2026
## Result
Stage 2 “Technical Foundation” is closed. R2-01…R2-06 implemented. The final state passed 469 unit tests, 20 instrumented tests for API 31/36, Python architecture tests, ktlint, detekt and lint without errors.
R2-04 is closed at the level of implementation and StrictMode checks. Frame timing on API 36 AVD turned out to be higher than the personnel budget, so the conclusion about the absence of jank is not made; testing on physical/OEM devices remains at stage 3. The official release of 2.4.0 has not changed: the APK in `dist/` is outdated, there is no production candidate. Local release verify used only a temporary CI key.
## Results for tasks
| ID | Result and proof |
|---|---|
| R2-01 | Screens receive dependencies through state-holders; AppGraph remains composition root. `UiSmokeTest` builds screens without AppGraph, for Robolectric `TestTrainChatApplication` is used. The absence of a ghost message without a selected room is checked. A single `MovieSelectionStore` replaced the duplication of movie selection. |
| R2-02 | Transport is divided into `RoomRouter`, `SignedMessageVerifier`, `ParticipantRoster`; the participant is stored by an immutable model, sendings are serialized by separate peer queues. `DeliveryResult` shows delivered and fallen participants; The UI displays an error. `closeAll()` cancels collectors. Unit stress test transmits competitive events to three peers and checks for partial delivery failure. |
| R2-03 | Added ports `RoomTransport` and `SessionHistory`; Python guard checks for the absence of cycles `chat↔data`, `chat↔connect`, `crypto↔proto`, `di↔notify`. Wire fields `closeReason` and `SystemEvent.kind` became typed enum with unknown values ​​saved. `ConnectionManager` reduced from 647 to 579 lines; auth/backoff policies are implemented and covered by unit tests. |
| R2-04 | Reading and saving the media library is done through the IO-worker; metadata operations do not do disk I/O on Main. The Instrumented StrictMode test passed on API 31 and API 36. Signing/Keystore in network paths was moved from the UI stream to IO; added a test that checks the execution flow. Diagnostics remains a Flow state. AVD frame metrics are saved, but are not used as an estimate of physical jank. |
| R2-05 | Java/Kotlin toolchain - 21; CI uses pinned action SHA, Python and release verifier; added verify-tag workflow. For a one-time keystore, CI generates a random password for each launch and stores the files in runner temp. JaCoCo reports are connected to CI. Baseline Profile generated in `app/src/release/generated/baselineProfiles/baseline-prof.txt`; cold-start macrobenchmark collects startup and frame metrics. |
| R2-06 | Added golden files of old, current and future schemes for chat history and rooms. Legacy/current data is read; the future scheme is saved without overwriting; release migration fixtures have passed instrumented tests. |
## Checks
| Check | Result |
|---|---|
| `:app:testDebugUnitTest` | 469 tests, 0 failures, 0 errors, 0 skipped. During the audit, the deleted unit test of the life cycle `PlaybackController` was restored; he passes. |
| `python -m unittest discover -s tools` | 9 tests, all passed |
| `:app:createDebugAndroidTestCoverageReport` on API 31 | 10 tests, 0 failures/errors/skipped; [XML](evidence/2026-12-15-stage2/instrumented-api31.xml), [exit code](evidence/2026-12-15-stage2/instrumented-api31-exit-code.txt) |
| `:app:createDebugAndroidTestCoverageReport` on API 36 | 10 tests, 0 failures/errors/skipped; [XML](evidence/2026-12-15-stage2/instrumented-api36.xml), [exit code](evidence/2026-12-15-stage2/instrumented-api36-exit-code.txt) |
| `:app:lintDebug` | 0 errors; 39 warnings and 5 hints. The previously identified new SuspiciousIndentation error has been resolved. |
| `:app:ktlintCheck`, `:app:detekt` | passed |
| JaCoCo unit report | 26.9% line coverage (2,739/10,176), 23.6% branch coverage (1,462/6,197). The plan has no minimum coverage threshold. |
| `:baselineprofile:assemble` and `:app:generateBaselineProfile` | passed; final profile - 15,546 lines, 1,599,713 bytes. |
| `:baselineprofile:connectedBenchmarkReleaseAndroidTest` on API 36 AVD | `coldStartup` passed, 5 iterations. `timeToInitialDisplayMs` median 723.2 ms; `frameDurationCpuMs` P90 224.0 ms; `frameOverrunMs` P90 273.0 ms. AndroidX emulator warning suppressed by argument `suppressErrors=EMULATOR`; [raw JSON](evidence/2026-12-15-stage2/macrobenchmark-api36-avd.json). |
| `:app:assembleRelease` + `.github/scripts/verify-release-apk.sh` | R8 release APK is assembled, verifier passed: v3 temporary CI certificate signing, versionCode 36, versionName 2.4.0, minSdk 31, `allowBackup=false`, 16 permissions without `WAKE_LOCK`. APK SHA-256: `26e84fef1610b9e68a4f3bb82a00d1e9175d3cd949d2c8ae26a498116717230c`. This is a packaging/signing workflow test, not a production APK. |
## Audit observations and transfer to stage 3
- StrictMode confirms the absence of disk operations of the media library on Main. AVD frame-overrun is higher than the personnel budget; this data cannot be considered a hardware assessment or proof of the absence of jank. The metering and profile are saved, checking the frame timing on the physical/OEM device remains part of step 3.
- CI workflow is configured for API 31/36 and archiving coverage, baseline-profile and benchmark outputs. YAML of both workflows has been parsed, shell syntax of signing steps has been checked using `bash -n`; GitHub CI itself was not launched in this work. The
-Production certificate was not used, the `v2.4.0` tag and the publication were not created. Production APK requires a build and the full affected Stage 3 Acceptance Matrix.
Local Build Reports: `app/build/reports/coverage/`, `app/build/reports/lint-results-debug.html`, and `baselineprofile/build/reports/androidTests/connected/`. The saved minimum instrumented/benchmark results are located in `docs/reviews/evidence/2026-12-15-stage2/`.
