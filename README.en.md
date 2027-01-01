> **Experimental BLE branch.** Install the same build from this branch on both phones. Enable Bluetooth, allow Nearby devices, create a room and scan its QR code. Confirm pairing if prompted. Released Wi-Fi builds cannot join BLE sessions.

# TrainChat

[Русский](README.md)

[![CI](https://github.com/LastBan-D/TrainChat/actions/workflows/ci.yml/badge.svg?branch=feature%2Fble-only)](https://github.com/LastBan-D/TrainChat/actions/workflows/ci.yml)
[![Release](https://img.shields.io/github/v/release/LastBan-D/TrainChat?label=release)](https://github.com/LastBan-D/TrainChat/releases/latest)
[![License: MIT](https://img.shields.io/badge/license-MIT-yellow)](LICENSE)
[![Android API 31+](https://img.shields.io/badge/API-31%2B-brightgreen)](#compatibility)

TrainChat synchronizes local video playback on two phones and provides chat **without internet access** over Bluetooth Low Energy (BLE). **Android 12 or later** and the same video file stored on **both** devices are required; video is not sent over the network.

Get the debug APK from a successful [CI run on this branch](https://github.com/LastBan-D/TrainChat/actions/workflows/ci.yml?query=branch%3Afeature%2Fble-only). Published releases use a different transport.

## Quick start

1. Install the same BLE build on both phones. Turn on Bluetooth and grant Nearby devices access.
2. Open **Rooms**. Choose **Create a room** and then **Create BLE room** on the host. On the other phone tap **Join** and scan the QR code or enter the room code. Confirm any Android pairing prompts and approve the guest on the host.
3. Choose the same movie from the library on both phones. Playback synchronizes pause and seek, with chat alongside it.

## Screenshots

Home and Player show the English interface on an API 36 debug emulator. Library and Settings show the Russian interface. The Player screenshot shows the Chat panel in its disconnected state.

| Home | Player and chat |
|---|---|
| ![Home](docs/screenshots/home-en.png) | ![Player with chat panel](docs/screenshots/player-chat-en.png) |

| Library | Settings |
|---|---|
| ![Library](docs/screenshots/library.png) | ![Settings](docs/screenshots/settings.png) |

## Installation

1. Extract the CI archive and select `app-debug.apk` under `outputs/apk/debug`. The debug build has its own app ID and separate history.
2. Allow installation from unknown sources for the app that opens the APK (your browser or file manager will prompt once).
3. Install and open the app. Updates require a matching signing key. Keep the existing installation if you need its history.

See “Tests and build” for a debug build and Gradle installation instructions.

## Usage

1. The host opens a Bluetooth LE L2CAP channel and advertises the room.
2. Share the QR code or room code privately with the guest. It contains the room secret.
3. The guest scans for the matching advertisement. Confirm system pairing if requested, then approve the guest in TrainChat.
4. Each person selects the movie from the library. The file must be stored on both devices; it is not transferred over the network.
5. Playback synchronizes the position and the chat supports text, replies, photos, and delivery and read statuses.
6. Notifications work in the background: a persistent connection notification and message notifications with a quick reply from the notification shade.

Android may request Nearby devices access when you create or join a room. The QR scanner needs camera access. You can enter the room code manually if the camera is unavailable.

## Language support

TrainChat supports Russian and English, with Russian as the fallback. On Android 13 and later, choose the language for TrainChat in Android's app language settings. On Android 12, TrainChat follows the system language. Release notes for the published 2.4.3 are in Russian; release status and current repair-branch notes are recorded in [README.md](README.md) and [CHANGELOG.md](CHANGELOG.md).

## Compatibility

- `minSdk 31` — Android 12 or later; `targetSdk 36`.
- Earlier acceptance runs used Android API 31 and 36 AVDs. Repeat device checks on the release commit. APIs 32–35 and physical devices were not covered by this acceptance run.
- Both phones need BLE L2CAP support. Hosting also requires BLE advertising. If only one device supports advertising, use it as host.
- Older Wi-Fi versions cannot join BLE rooms. Upgrade both phones before reconnecting. Legacy address fields are retained for history compatibility.

## Build identity and troubleshooting

This branch is experimental. Identify a build by its commit and APK digest. A version number alone cannot distinguish the transport. Keep the installed production app if its history matters. The debug package is `dev.trainchat.debug`. Different CI runs may use different signing keys.

If the room is missing, verify Nearby devices access and Bluetooth on both devices, confirm the host can advertise and retry with the current room code. If necessary, switch roles. Camera access is optional. A Bluetooth pairing dialog and the host’s room approval are separate steps.

[Transport and timing](docs/ble-architecture.md) · [Two-emulator test plan](docs/ble-emulators.md) · [Hardware checklist](docs/ble-checks.md)

## Limitations

- Chat and playback work offline. The manual update check in Settings contacts GitHub and requires internet access.
- Video stays on each device. Use the same local video file on both phones for synchronized viewing. The player displays a warning when it detects different files.
- Each room's history is stored separately and encrypted with a key in Keystore. Opening a room loads the latest page and older pages load on demand; loaded page text/photos remain in memory until the room is switched. If the history cannot be read, the original file is preserved and new messages are kept in a separate encrypted pending file for that room until a retry succeeds; **Retry** is available in the room. A pending read action applies only to messages present when the user marked the room read; messages received afterwards stay unread. Clearing history removes pending and staging data for the supported scope. [2.4.2 notes](docs/releases/2.4.2.md) · [History review](docs/reviews/2026-12-20-release-readiness.md#current-review-of-242)
- In 2.4.2, a selected document keeps its persisted read grant even if its library row is removed or evicted. The app releases the grant once both the library and the selection let it go. If Android revokes access, the library row offers a new picker grant.
- The sync listener follows the active player across screens, including when playback is controlled through SystemUI from Chat or Library. Media matching also checks the prepared content generation. Replacement while Player is off-screen remains an open acceptance case. [Follow-up review](docs/reviews/2026-12-22-follow-up-review.md)
- A version 2.3.1 file without a room identifier is not migrated because its messages cannot safely be assigned to a specific room.
- Test background operation and reconnects on the actual phones before a trip. See the [two-phone checklist](docs/ble-checks.md).

## Permissions

The BLE build’s merged manifest requests 14 Android permissions and one app-specific signature permission for AndroidX receiver registration. The Android permissions cover Bluetooth scanning, advertising and connection, network state, user-initiated version checks, notifications, foreground services, QR scanning, access to local videos, and `WAKE_LOCK` declared by Media3. [Source manifest](app/src/main/AndroidManifest.xml) · [Release APK verification](.github/scripts/verify-release-apk.sh)

## Tests and build

[CI on d9cd33e](https://github.com/LastBan-D/TrainChat/actions/runs/53189175793) ran API 31 and API 36 instrumentation independently. A paired AVD session and hardware measurements remain unverified.

Run these commands from the repository root.

```powershell
.\gradlew.bat :app:testDebugUnitTest
.\gradlew.bat :app:lintDebug
.\gradlew.bat :app:ktlintCheck
.\gradlew.bat :app:detekt
.\gradlew.bat :app:assembleDebug
.\gradlew.bat :app:assembleRelease
```

Run Android instrumentation on a connected device or emulator.

```powershell
.\gradlew.bat :app:connectedDebugAndroidTest --no-configuration-cache
```

Use JDK 21, Android SDK 37.1 (`compileSdk 37`, minor 1), and Build Tools 37.0.0. Gradle targets JVM 21 for Kotlin and Java. Release builds use an external signing configuration. Install a debug build with `adb install -r app\build\outputs\apk\debug\app-debug.apk`. [Environment and signing setup](SETUP.md)

CI triggers, Dependency Review, and CodeQL are listed in [CONTRIBUTING.md](CONTRIBUTING.md#ci-checks). The build uses Kotlin 2.4.21, which is within the pinned CodeQL extractor's supported range. Under the historical owner decision of 2026-12-23 (R-03 removed, HOLD lifted), hosted CI and CodeQL Kotlin analysis were recommended post-release checks for 2.4.2 and remain gates for future releases; see [PLAN.md](PLAN.md) for the published 2.4.3 status and the historical 2.4.2 acceptance record. See [CONTRIBUTING.md](CONTRIBUTING.md#ci-checks) and [PLAN.md](PLAN.md#owner-decision-2026-12-23-r-03-removed-hold-lifted).

## How it works

- **BLE discovery:** The host advertises a room selector in a service UUID. The low byte carries the dynamic PSM. The guest masks that byte when scanning and reads the current PSM again on reconnect.
- **Pairing:** QR and manual codes bootstrap the same authenticated session. The public advertisement alone grants no access.
- **Encryption:** PSK + ephemeral ECDH P-256 → HKDF-SHA256 → AES-256-GCM for each frame, using standard JCA.
- **Device identities:** each installation has its own EC P-256 signing key in Keystore. `Hello` proves key ownership; messages, edits, deletions, reactions, and photo chunks are signed. On approval, the host binds the key to the installation; an ID without its key is rejected.
- **Messenger:** text, replies, edits, deletion, copying, captioned photos, typing status, delivery status, and read status.
- **History:** each room persists across restarts in encrypted bounded chunks, encrypted photo attachments and an encrypted index; migration from older snapshot formats is staged and verified, and the key is stored in Android Keystore.
- **Video:** played from local storage, not sent over the network.
- **Synchronization:** In power saving mode the guest ignores errors below 90 ms, adjusts playback speed for up to four seconds at 90–120 ms and seeks above 120 ms. Paused playback uses position corrections only. [Earlier emulator measurements](docs/reviews/playback-2026-12-14-final/README.md) predate BLE.
- **Chat controls:** a separate chat button, badges, and full-screen mode in the player.
- **Background notifications:** foreground service + `MessagingStyle` + quick reply; the channel and notification are `PRIVATE` (message text is hidden on the lock screen).
- **Connection monitoring:** Every five seconds the liveness loop checks incoming traffic. Recent messages suppress redundant probes. The silence threshold is 18 seconds.

See the [project plan](PLAN.md) for priorities, the [release checklist](RELEASE.md) for publication, and the [release readiness review](docs/reviews/2026-12-20-release-readiness.md) for candidate test results.

## Repository note

Git history contains one old APK (`dist/TrainChat-0.5.0-wifi-apk`, about 50 MB), committed before binary-file rules were introduced. The current `.gitignore` excludes APKs, but `.git` in a fresh clone is still larger than the source. History rewriting is intentionally avoided because it invalidates hashes in existing clones and tags. If needed, history can be trimmed in a separate decision (for example, with `git filter-repo`).

## License

MIT — see [LICENSE](LICENSE).
