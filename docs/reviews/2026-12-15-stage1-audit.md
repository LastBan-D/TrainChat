# Stage 1 closing audit - stabilization
**Date:** 12/15/2026
**Project:** TrainChat 2.4.0, stage 1 (R1-01…R1-09)
**Result:** stabilization changes implemented; all nine points of the stage are closed. Release 2.4.0 has not been accepted or published: the full release run and testing on real/OEM devices remains a separate gate.
## Checking plan items
| ID | Done | Test materials |
|---|---|---|
| R1-01 | Sending now ends with `Failed` on error, cancellation or room change; retry checks the session room and generation. Edit/delete/react return the result, errors are visible; edit optimistic with rollback; send/edit is limited to 4096 characters. | `ChatRepositoryTest`, `ChatSigningTest`, `VirtualPhonesIntegrationTest`, UI smoke test for repeating history error. |
| R1-02 | FGS status and playback notification text are synchronized; a one-time explanation/repeat notification permission request distinguishes between the first refusal and the transition to Settings. Approval when the application is minimized is clearly limited, the reason is shown to the user. | `ChatSyncService`, `NotificationChannels`; `ManifestContractTest`, `NotificationChannelsTest`, `SessionActionReceiverLogicTest`. |
| R1-03 | Wi-Fi failure no longer automatically starts the shared network; added Allow/Settings and manual camera path; partial access to the media library can be requested again. | `WifiPermissionsTest`, `MediaPermissionsTest`; instrumented `mediaPermissionDeniedShowsRetryError` on API 31 and 36. |
| R1-04 | Removed automatic WPA3 retry after cancellation/unclear result; added backoff and binding TCP/UDP sockets to the selected Wi-Fi `Network`; liveness is sent to IO with an interval of 5 s and a timeout of 18 s. | `WifiRetryPolicyTest`, `ConnectionManagerTest`, `VirtualPhonesIntegrationTest`; code `WifiNetwork`, `GuestConnector`, `UdpDiscovery`, `LivenessLoop`. |
| R1-05 | Host TCP server binds to the room address, closes the socket and exits with a bind error; Interface addresses are collected through `ConnectivityManager` links. | `TcpServerTest` checks for bind to an address and fails for an unreachable address. For actual OEM interfaces, see restrictions below. |
| R1-06 | After `ENDED` solo/host returns to the beginning and starts the video; fullscreen hides system bars; Back removes fullscreen before exiting; buffering/error states are visible. | P-01 manually passed on API 36; images in `evidence/2026-12-15-stage1/`. `PlaybackControllerReleaseTest` runs on both APIs. |
| R1-07 | Enhanced atomic recording and quarantine processing; schema version is preserved, the unknown version does not overwrite the data; resume keys are stable, install token is wrapped in Keystore AES-GCM; clearing room history deletes `lastSession`. | `AtomicFileWriterTest`, `HistoryRecoveryTest`, `MessageStoreTest`, `RoomHistoryRepositoryTest`, `SettingsStoreTest`; instrumented migrations 2.3.2/2.3.3 to API 31 and 36. |
| R1-08 | The order by local sequence is fixed; peer fields, pending images, base64 and decoding are limited; Substitution of author/slot is prohibited; UI communicates history limits. | `ChatRepositoryTest`, `ChatImageStorageTest`, `ImageChunkAssemblerTest`, `VirtualPhonesIntegrationTest`. |
| R1-09 | Join is protected by `FLAG_SECURE` and autofill is disabled; sensitive clipboard is cleared at stop; diagnostic output masks network data; playback notification private; QR/compression/EXIF errors are shown, URI grants are released. | `MainActivitySmokeTest`, `UiSmokeTest`, `ManifestContractTest`; checking Android permission by failure on API 31 and 36. |
## Runs
- `:app:testDebugUnitTest`: **459 tests**, 0 failures, 0 errors, 0 skipped.
- `:app:connectedDebugAndroidTest`: **API 31 — 9/9**, **API 36 — 9/9**, 0 failures/errors/skipped on each. Includes UI smoke, media library permission failure, history migration and player release.
- `:app:ktlintCheck`, `:app:detekt`: successful.
- `:app:lintDebug`: 0 errors, **38 warnings and 5 hints**. Among the warnings are lint recommendations for synchronous `SharedPreferences.commit()` (synchronous commit is selected for stage settings) and other API/style recommendations. Full lint is not clean; findings are listed in `app/build/reports/lint-results-debug.html`.
- `git diff --check`: no whitespace errors; Git reports LF/CRLF conversion in the working copy.
## Manual P-01
Run performed on `TrainChat_API36 (AVD)`, serial `emulator-5554`, Android 16 / API 36, on debug APK SHA-256 `B9749D560DD0D0136A4921063F5A1001D8E4D92F95FB0C3085E06EF2F9D98EFD`. Used local `test.mp4` with duration 1:01; the script was executed without a room.
Playback started; stopped at 0:09 (the button changed to “Play”), moved seek to 0:52 and confirmed the frame change; After the short clip ended, it restarted from the beginning. I switched the device to landscape and back. Fullscreen removed system panels; Back returned the normal player screen, the next Back returned to the library.

The seek observation with status and time is saved in [`P01-seek-observation.txt`](evidence/2026-12-15-stage1/P01-seek-observation.txt).
![Pause at 0:09](evidence/2026-12-15-stage1/P01-paused.png)
![Fullscreen without system panels](evidence/2026-12-15-stage1/P01-fullscreen.png)
![The player after turning to landscape](evidence/2026-12-15-stage1/P01-landscape.png)
The screenshot archived for returning from fullscreen is byte-identical to the pause screenshot above. The return is described in the manual observation.
![After the end of the short playback clip started from the beginning](evidence/2026-12-15-stage1/P01-ended-replay.png)
## Audit and release restrictions
- Wi-Fi off/on, general Wi-Fi network with cellular enabled, hotspot/WPA3 behavior and OEM interface names were checked by policy/socket tests and code binding, but not on physical phones. This is left for device acceptance.
- P-01 was manually tested for API 36 in a solo scenario; The Back UI chain with chat and dock connected has not been tested with two real devices. Instrumentation on API 31/36 passed, but does not replace such network acceptance.
- Stage 1 tested on debug APK. The previous signed `dist/TrainChat-2.4.0-release.apk` refers to the initial state of stage 0 and does not contain these changes; Before publication, a new build and the full release matrix from section 1 of the plan are needed.
The report records the closure of engineering stage 1 and does not constitute acceptance or permission to publish 2.4.0.
