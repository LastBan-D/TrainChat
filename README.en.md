> **Experimental BLE branch.** Install the same build from this branch on both phones. Enable Bluetooth, allow Nearby devices, create a room and scan its QR code. Confirm pairing if prompted. Released Wi-Fi builds described below cannot join BLE sessions.

# TrainChat

[Русский](README.md)

[![CI](https://github.com/LastBan-D/TrainChat/actions/workflows/ci.yml/badge.svg)](https://github.com/LastBan-D/TrainChat/actions/workflows/ci.yml)
[![Release](https://img.shields.io/github/v/release/LastBan-D/TrainChat?label=release)](https://github.com/LastBan-D/TrainChat/releases/latest)
[![License: MIT](https://img.shields.io/badge/license-MIT-yellow)](LICENSE)
[![Android API 31+](https://img.shields.io/badge/API-31%2B-brightgreen)](#compatibility)

TrainChat synchronizes local video playback on two phones and provides chat **without internet access** over local Wi-Fi. **Android 12 or later** and the same video file stored on **both** devices are required; video is not sent over the network.

**[Download the APK](https://github.com/LastBan-D/TrainChat/releases/latest)** — open the latest release page on your phone.

## Quick start

1. Install the APK on both phones and connect them to the same Wi-Fi network (a router or hotspot hosted by the host phone).
2. Tap **Start** on both phones. On the first, choose **Create a room** and show the QR code. On the second, choose **Join** and scan the QR code or enter the room code manually. The host approves the request.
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

1. Download the APK from the [latest release](https://github.com/LastBan-D/TrainChat/releases/latest).
2. Allow installation from unknown sources for the app that opens the APK (your browser or file manager will prompt once).
3. Install and open the app. To keep your app data when updating, install the new APK over the existing installation.

See “Tests and build” for a debug build and Gradle installation instructions.

## Usage

1. One phone creates a room: it starts a local hotspot (`LocalOnlyHotspot`) or uses an existing shared network.
2. The room screen shows a QR code containing the address, port, key (PSK), and network parameters. The room code can also be entered manually.
3. The guest connects. Android joins the hotspot and the host approves the guest.
4. Each person selects the movie from the library. The file must be stored on both devices; it is not transferred over the network.
5. Playback synchronizes the position and the chat supports text, replies, photos, and delivery and read statuses.
6. Notifications work in the background: a persistent connection notification and message notifications with a quick reply from the notification shade.

Android may request Wi-Fi permissions when you create or join a room. The QR scanner needs camera access. You can enter the room code manually if the camera is unavailable.

## Language support

TrainChat supports Russian and English, with Russian as the fallback. On Android 13 and later, choose the language for TrainChat in Android's app language settings. On Android 12, TrainChat follows the system language. Release notes for the published 2.4.3 are in Russian; release status and current repair-branch notes are recorded in [README.md](README.md) and [CHANGELOG.md](CHANGELOG.md).

## Compatibility

- `minSdk 31` — Android 12 or later; `targetSdk 36`.
- Earlier acceptance runs used Android API 31 and 36 AVDs. Repeat device checks on the release commit. APIs 32–35 and physical devices were not covered by this acceptance run.
- Automatic discovery on a shared network is incompatible between versions 2.3.2 and 2.3.3. Update both devices; entering the host address manually works.
- Protocol 2.4 is incompatible with the published 2.3.3 release. Both devices must be updated for a 2.4 room.

## Release and maintenance

The latest published stable release is TrainChat 2.4.4 (build 42). Install [TrainChat-2.4.4-release.apk](https://github.com/LastBan-D/TrainChat/releases/download/v2.4.4/TrainChat-2.4.4-release.apk) over the existing app on both phones to keep local history and settings. [Release notes](docs/releases/2.4.4.md)

TrainChat 2.4.5 (build 43) is being prepared. Version 2.4.4 remains stable until the next release is published.

[2.4.4 (42)](docs/releases/2.4.4.md) is in preparation. A room stays paired with its first guest until the host closes it.

To update from 2.4.1, install the signed APK from the [latest GitHub release](https://github.com/LastBan-D/TrainChat/releases/latest) over the existing installation. Android verifies the shared signing certificate. Use compatible 2.4.x versions and the same local video on both devices.

## Limitations

- Watching together and chat work without internet access: both phones must be on the same local network (the host's hotspot or a shared router). Manually checking for a new version in Settings contacts GitHub and requires internet access.
- Video stays on each device. Use the same local video file on both phones for synchronized viewing. The player displays a warning when it detects different files.
- Each room's history is stored separately and encrypted with a key in Keystore. Opening a room loads the latest page and older pages load on demand; loaded page text/photos remain in memory until the room is switched. If the history cannot be read, the original file is preserved and new messages are kept in a separate encrypted pending file for that room until a retry succeeds; **Retry** is available in the room. A pending read action applies only to messages present when the user marked the room read; messages received afterwards stay unread. Clearing history removes pending and staging data for the supported scope. [2.4.2 notes](docs/releases/2.4.2.md) · [History review](docs/reviews/2026-12-20-release-readiness.md#current-review-of-242)
- In 2.4.2, a selected document keeps its persisted read grant even if its library row is removed or evicted. The app releases the grant once both the library and the selection let it go. If Android revokes access, the library row offers a new picker grant.
- The sync listener follows the active player across screens, including when playback is controlled through SystemUI from Chat or Library. Media matching also checks the prepared content generation. Replacement while Player is off-screen remains an open acceptance case. [Follow-up review](docs/reviews/2026-12-22-follow-up-review.md)
- A version 2.3.1 file without a room identifier is not migrated because its messages cannot safely be assigned to a specific room.
- Android 12 or later. On Android 13 or later, Wi-Fi permissions are requested when creating or joining a room, not at startup.

## Permissions

The 2.4.5 candidate's merged manifest requests 17 Android permissions and one app-specific signature permission for AndroidX receiver registration. The Android permissions cover local networking, user-initiated version checks, notifications, foreground services, QR scanning, access to local videos, and `WAKE_LOCK` declared by Media3. [Source manifest](app/src/main/AndroidManifest.xml) · [Release APK verification](.github/scripts/verify-release-apk.sh)

## Tests and build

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

- **Shared Wi-Fi:** both phones use one network (hotspot or router). The host is discovered over UDP and communication uses TCP. Speed depends on Wi-Fi; peak throughput has not been measured.
- **QR connection:** The app generates v5 pairing codes with the room address, port, shared key, host signing public key, and hotspot details when applicable. The guest uses `WifiNetworkSpecifier` to join a hotspot. An existing shared network is also supported.
- **Encryption:** PSK + ephemeral ECDH P-256 → HKDF-SHA256 → AES-256-GCM for each frame, using standard JCA.
- **Device identities:** each installation has its own EC P-256 signing key in Keystore. `Hello` proves key ownership; messages, edits, deletions, reactions, and photo chunks are signed. On approval, the host binds the key to the installation; an ID without its key is rejected.
- **Messenger:** text, replies, edits, deletion, copying, captioned photos, typing status, delivery status, and read status.
- **History:** each room persists across restarts in encrypted bounded chunks, encrypted photo attachments and an encrypted index; migration from older snapshot formats is staged and verified, and the key is stored in Android Keystore.
- **Video:** played from local storage, not sent over the network.
- **Synchronization:** the host publishes a position anchor and the guest adjusts playback speed or position. The qualifying 2026-12-14 run on two API 36 emulators had p95 of 19–67 ms across four runs (calibrated and historical calculations matched); physical devices were not measured. Method, test limits, and traces are in the [report](docs/reviews/playback-2026-12-14-final/README.md).
- **Chat controls:** a separate chat button, badges, and full-screen mode in the player.
- **Background notifications:** foreground service + `MessagingStyle` + quick reply; the channel and notification are `PRIVATE` (message text is hidden on the lock screen).
- **Connection monitoring:** the liveness loop runs every 5 seconds and uses an 18-second threshold for missing replies. UDP discovery finds the host when its address is unknown.

See the [project plan](PLAN.md) for priorities, the [release checklist](RELEASE.md) for publication, and the [release readiness review](docs/reviews/2026-12-20-release-readiness.md) for candidate test results.

## Repository note

Git history contains one old APK (`dist/TrainChat-0.5.0-wifi-apk`, about 50 MB), committed before binary-file rules were introduced. The current `.gitignore` excludes APKs, but `.git` in a fresh clone is still larger than the source. History rewriting is intentionally avoided because it invalidates hashes in existing clones and tags. If needed, history can be trimmed in a separate decision (for example, with `git filter-repo`).

## License

MIT — see [LICENSE](LICENSE).
