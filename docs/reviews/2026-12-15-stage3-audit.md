# Stage 3 closing audit - 12/15/2026
## Result
**Stage 3 is closed.** The manual acceptance matrix was made on a signed APK 2.4.0 (`versionCode 36`) in AVD API 31 and API 36. General The Wi‑Fi network between the emulators has been checked; hotspot scenarios, code login, recovery, background notifications and behavior after permission denial were separately checked.
QR camera checks were not performed; alternative manual code entry passed. The entire scope of acceptance is limited to AVD API 31/36.
## APK and sources
| Field | Result |
|---|---|
| APK | `app/build/outputs/apk/release/app-release.apk` |
| Version | 2.4.0 / 36, minSdk 31 |
| SHA-256 APK | `44b0369fe393050e747f8f0bc7bec313eaaa5a638e485ae6f28aabdf592ac67` |
| SHA-256 Certificate | `57924ea72ad0e2a935d0d7928acc9275f1c3e767f8c0600db5e0418ff1cb7d9d` (TrainChat, v3) |
| Original photo | [source-manifest.sha256](evidence/2026-12-15-stage3/source-manifest.sha256), 232 files; SHA-256 manifest `21d92d37dcc2e99e3090d51ad2cb702d2afd779c64a957e60a9f437b8a01aa51` |

The final build passed `:app:assembleRelease`, v3 signature verification, and package/version/minSdk verification. The candidate was not published, the tag and GitHub Release were not created. Fixed incoming notification cancellation before the final build: messages are marked read only when Chat is in RESUMED. Early MediaSession creation saved in `PlaybackService`.
## Environment
| AVD | Role | API/model | Topology |
|---|---|---|---|
| `emulator-5558` | presenter | 31/`emulator64_x86_64_arm64` | shared emulated Wi‑Fi network and hotspot |
| `emulator-5556` | guest | 36 / `sdk_gphone64_x86_64` | common emulated Wi‑Fi network and hotspot |
## Acceptance matrix
| ID | Result and proof |
|---|---|
| U-01 | 2.3.3 updated to APK 44b on API 31/36 over a shared Wi‑Fi network. Text, system photo and ❤️ are preserved in one copy; audio offset parameters `144 ms` and `−84 ms`, recent room, and room return are preserved; no history read error occurred. |
| U-02 | On one APK 44b, the 2.4.0 pair exchanged control text without duplicates. The 2.3.3/2.4.0 pair showed a controlled "Room code not recognized" on an incompatible code; the application remained functional. The 2.4.0 re-pair connected and exchanged data. |
| U-03 | Clean install and live room entry completed in AVD Matrix; The resulting APK was also installed and ran on both versions of Android. |
| C-01 | On APK 44b, an incorrect manual code gave "Room code not recognized"; repeat with the host code connected the guest. The presenter saw the connected guest. |
| C-02 | API 36: Nearby devices failure indicated manual entry of code and address; permission was granted in the system settings, re-entry was successful. The camera failure also left the manual route available. |
| C-03 | On APK 44b, the presenter rejected approval; the guest received an obvious error, repeated the login, the host allowed it, and the connection was completed. Timeout and repeated approval request are also checked in the matrix. |
| C-04 | On APK 44b Wi‑Fi was turned off and on. The guest confirmed reconnection in the list of recent rooms; both parties returned to the chat, the control message was present once. Restoration requires user confirmation. |
| P-01 | Start/pause, seek `+10`, landscape-rotate and fullscreen passed. The seek command reached the guest; a brief shift of about a second was recorded. |
| P-02 | Miscellaneous files gave the status "Miscellaneous files"; selecting the same file on both AVDs restored “Synchronously”. |
| M-01 | Text, system photo, reaction, quoted answer, edit, delete individual message and return to player are checked in the matrix. On APK 44b, text and reply are additionally confirmed on both sides; Photo/reaction confirmed by U-01. Editing and deleting were tested on the previous candidate with the same UI; final editing of ChatScreen is limited to the lifecycle moment of markRead. |
| N-01 | API 36: Allowing notifications, media controls, play/pause with lock screen and quick response are gone. After the lifecycle fix, the incoming notification remained visible in the background; pressing opened Chat once and cleared the notification. |
| L-01 | The two AVDs spent 20 min 24 s in the room; 20 control messages were delivered once, processes remained alive, `ANR/FATAL` was not found in the selected logcat filters. PSS increased by approximately 1.2 MB for the host and 3.6 MB for the guest; A separate leak profiler was not used. |
### R3-03 - background and notifications
After early initialization, the MediaSession SystemUI showed the player card with controls; lock screen play/pause controlled playback. Quick reply created one entry. On APK 44b, the transition to Chat by incoming notification was confirmed after the fix markRead.
### R3-04 - process death and clean launch
Kill on Chat, Player and Join restored the expected route/session; there was no empty chat and eternal Sending. U-03 confirmed a clean installation and a working room.
### R3-05 - limited access to the media library auditor

- **R3-01…R3-05 are closed** according to the specified matrix AVD.
- The check does not prove behavior on other Android implementations; they were not required for Stage 3.
- Release gate and publication belong to Stage 6 and remain separate tasks in the plan.
- `git diff --check` completed; The automatic Gradle test suite was not re-run as part of this final audit.
