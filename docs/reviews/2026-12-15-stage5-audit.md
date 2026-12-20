# Stage 5 closing audit - 12/15/2026
## Summary
**Stage 5 is closed based on checks and evidence below.** Added unit/Robolectric tests for notifications, quick response, notification coordinator, foreground service, URI grants and image compression; checks for process death, rotation and PlaybackService control have been strengthened. CI now requires a minimum of 25% line coverage, runs Python checks, release APK checks, instrumentation on API 31/36 and process-death smoke; API branch 36 builds, verifies, installs and runs release APK with a one-time key.
| Check | Result |
|---|---|
| Unit/Roboelectric | 493 tests, 0 failures, 0 errors, 0 skipped |
| Instrumented | 13 tests on API 31 and 13 on API 36, without errors |
| Python | 12/12 |
| JaCoCo unit line coverage | 27.47%; CI threshold 25% |
| lint/detekt/ktlint | successful |
| Process-death smoke | API 31 and API 36: application returns to Home without empty chat |
| Release smoke | release APK 2.4.0/versionCode 36 built, tested, installed and running on a clean API 36 AVD |

## Changes
- Notifications: unit tests ChatNotifier, ReplyReceiver and ChatNotificationCoordinator; the logic of the text response and dispatch has been moved to tested functions.
- Foreground service: start/stop/start failure checked `ChatSyncService`; the transition of the service to start or stop is carried out in a small helper.
- Playback: instrumented test of starting the PlaybackService, publishing the MediaSession and releasing the player; tested reuse and explicit release of PlaybackController. Separate unit tests cover host/guest policy for seek and movie completion in `PlaybackSyncBridge`.
- Photo and picker: tested image compression and safe release of revoked/obsolete persistable URI grant.
- Chat integration: `VirtualPhonesIntegrationTest` enhanced with PlaybackSync/seek anchor check between virtual roles; text, photo and reconnect checks are saved.
- Android UI: added turning Home to landscape and setting/unchecking FLAG_SECURE on the Join screen; process-death smoke starts the debug application again and checks Home through the UI hierarchy.
- CI: `tools/check_coverage.py` fail-closed reads JaCoCo XML; its threshold is checked by unit tests. Workflow also performs release install/launch smoke on API 36.
## R5-02 - emulators, host/guest and release
Two-device host/guest script (text, photo, reconnect, playback seek) documented in [Phase 3 audit](2026-12-15-stage3-audit.md); protocol scripts text/photo/seek/reconnect are additionally automated in `VirtualPhonesIntegrationTest`. In stage 5, the release path was re-traversed on a clean API 36 AVD. The verified APK is signed with a one-time local CI key, not a publishing key:
- SHA-256 APK: `623940f8c2eecbce3a65fda97a28e2bce64cdc5dab31599abd30aef3e33ea173`.
- CI Certificate: `df5406874e76ff18ab6a227c66560a319ca7a06df16cc6a7bd87a5703ba06c53`.
- Size: 6,805,083 bytes; version 2.4.0, versionCode 36, minSdk 31; WAKE_LOCK permission missing.

**Limitation:** A separate instrumented harness with two independent Android processes is not left in the project. The experimental debug service froze when writing a playback anchor to a TCP session and gave unstable results; The check has been stopped and the experimental code has been removed. Therefore, R5-02 relies on a real two-AVD manual stage 3 acceptance and an existing protocol integration test, rather than a new separate cross-process test runner. Hosted GitHub Actions workflow was not run in this audit; CI gate is implemented in workflow and its Gradle/Python/release steps are tested locally.
## R5-03 - recovery, adaptability and availability
- On API 31/36 force-stop/relaunch smoke confirmed that the debug application returns to Home and does not open an empty chat.
- Instrumented UI suite contains a landscape rotation check and completed 13/13 on every version of Android.
- Semantic accessibility/contrast checks and UI hierarchy are described in [Phase 4 audit](2026-12-15-stage4-audit.md). Accessibility Scanner and manual TalkBack voice check were not performed; the limitation remains explicit.
## R5-04 - CI

Workflow is required for push in `master`/`feature/**` and pull request. It fails the build if JaCoCo XML is missing/invalid or coverage is below the threshold (25% at the time of stage 5; from 2.4.1 - 27%), with errors in Python, lint, ktlint, detekt, release verify, API 31/36 instrumentation, process-death smoke, as well as with unsuccessful release build/installation/launch. This signing key is not used for verification.
## Artifacts and output
Full JUnit XML/HTML, two instrumentation reports, JaCoCo XML and lint SARIF are saved in [evidence/2026-12-15-stage5](evidence/2026-12-15-stage5/). Python/Gradle and release smoke logs remain local: `.gitignore` excludes `*.log`, so they are not included in the pure clone. The temporary key and `keystore.properties` were in the ignored `app/build/stage5-smoke`; were not added to the repository.
Checks are closed by R5-01...R5-04 with the automation limitation of R5-02 specified above. There was no official release or publication; These are the tasks of stage 6. `git diff --check` is completed after the report is completed.
