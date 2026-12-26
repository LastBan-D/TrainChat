# Stage 0: execution and audit - 12/14/2026
## Scope and initial state
The audit was performed according to the criteria of section 3 `PLAN.md`. Instructions within the plan
are used as stage criteria; they do not mean permission to publish the APK.
Verified sources, manifest, Gradle/CI, documentation, local signature files,
Git status and presence of Android devices via `adb devices -l`.
The working tree already contained uncommitted changes `PLAN.md`. They were saved by
without being overwritten and were not included in the commit. At the time of the audit, Android devices and
emulators are not connected.
## Result of tasks
| ID | Status | Audit result |
|---|---|---|
| R0-01 | Partially | `trainchat-release.jks` and `keystore.properties` have been moved from the project directory to `%USERPROFILE%\\.trainchat\\secrets`; Directory and file ACLs leave access to the current account. `git grep` password values ​​are empty, signature files are not tracked. `:app:signingReport` and the release build confirmed access to the previous key; `apksigner` confirmed v3 and the previous SHA-256 certificate. Two separate offline backups and recovery from offline media failed. |
| R0-02 | Partially | The complete matrix U-01...U-03, C-01...C-04, P-01/P-02, M-01, N-01, rotation and L-01 is in the current `PLAN.md`. The plan file remains uncommitted; owner confirmation and commit criteria are not closed. |
| R0-03 | Open | `PlaybackNotification` is created from `PlayerScreen` and is detached when it is deleted. `MediaSession`/`ExoPlayer` live in `PlaybackController`, but there is no separate `MediaSessionService`. `ChatSyncService` is declared with type `specialUse`; player operation in the background, lock screen play/pause/stop and resource release are not confirmed. |
| R0-04 | Open | The pause setting is saved, but the `ON_STOP`/`ON_START` handler is located in `PlayerScreen` and is tied to the lifecycle of the screen. Global behavior with Home, Chat and Settings has not been confirmed. |
| R0-05 | Partially | The last session is saved; Home offers a manual return, the notification requests to open a chat, `MainActivity` accepts the new intent. Restore draft/edit/search/fullscreen and kill scripts on Player/Chat/Join are not confirmed. |
| R0-06 | Not closed | There is a secure handshake and `Hello` verification, but the necessary checks for photo authorship, ack/ready/media/playback attribution and replay Hello rejection are not accepted according to the plan's criteria. We need targeted tests/scenarios and a solution for host-key pinning. |
| R0-07 | Partially | CI already uses JDK 21 and collects release on a one-time key. Python unittest and release APK signature verification are added to this stage. Actions in workflow are still specified by mutable version tags, not SHA; hosted CI did not start. |
| R0-08 | Open | There are no connected devices. No ready-made protocol `device-smoke` was found in the project; shared network, hotspot and manual run on two Android 12+ are not prepared/tested. |
## Local changes made
- Gradle by default loads signature configuration from
`%USERPROFILE%\\.trainchat\\secrets\\keystore.properties` (Windows) or
`~/.trainchat/secrets/keystore.properties`; path can be overridden via
`TRAINCHAT_KEYSTORE_PROPERTIES`.
- Absolute path `storeFile` is processed separately from relative path.
- Instructions and example configuration updated to be stored outside of checkout.
- CI runs Python unittest and verifies the signature of the built release APK.
- Local passed `:app:signingReport`, `:app:assembleRelease`, APK
verification via `apksigner` (v3, previous certificate), 7 Python tests and `git diff --check`.
## Audit conclusion
Stage 0 **not completed**. P0-criteria not closed: backups/restores
key and fixation of the received matrix. R0-03…R0-08 are also open; Until
P0/P1 is closed and the full acceptance matrix is ​​closed, 2.4.0 cannot be released.
Local build verifies the signature path and APK packaging, but does not replace hosted CI,
manual acceptance on devices, background playback verification, or verification of
key recovery from an offline copy.
