# TrainChat

[![CI](https://github.com/LastBan-D/TrainChat/actions/workflows/ci.yml/badge.svg)](https://github.com/LastBan-D/TrainChat/actions/workflows/ci.yml)
[![Release](https://img.shields.io/github/v/release/LastBan-D/TrainChat?label=release)](https://github.com/LastBan-D/TrainChat/releases/latest)
[![License: MIT](https://img.shields.io/badge/license-MIT-yellow)](LICENSE)
[![Android API 31+](https://img.shields.io/badge/API-31%2B-brightgreen)](#compatibility)

TrainChat synchronizes local video playback on two phones and provides chat **without internet access** over local Wi-Fi. Android 12 or later and the same video file stored on **both** devices are required; video is not sent over the network.

**[Download the APK](https://github.com/LastBan-D/TrainChat/releases/latest)** — open the latest release page on your phone.

## Quick start

1. Install the APK on both phones and connect them to the same Wi-Fi network (a router or hotspot hosted by the host phone).
2. On the first phone, tap “Create room” and show the QR code. On the second, choose “Join” and scan it; the host approves the request.
3. Choose the same movie from the library on both phones. Playback synchronizes pause and seek, with chat alongside it.

## Screenshots

Captured on an API 36 emulator.

| Home | Room |
|---|---|
| ![Home](docs/screenshots/home.png) | ![Room](docs/screenshots/rooms.png) |

| Library | Settings |
|---|---|
| ![Library](docs/screenshots/library.png) | ![Settings](docs/screenshots/settings.png) |

## Installation

1. Download the APK from the [latest release](https://github.com/LastBan-D/TrainChat/releases/latest).
2. Allow installation from unknown sources for the app that opens the APK (your browser or file manager will prompt once).
3. Install and open the app. To update, install the new APK over the old one without uninstalling; chat history is preserved.

See “Tests and build” for a debug build and Gradle installation instructions.

## Usage

1. One phone creates a room: it starts a local hotspot (`LocalOnlyHotspot`) or uses an existing shared network.
2. The room screen shows a QR code containing the address, port, key (PSK), and network parameters. The room code can also be entered manually.
3. The guest connects. Android joins the hotspot and the host approves the guest.
4. Each person selects the movie from the library. The file must be stored on both devices; it is not transferred over the network.
5. Playback synchronizes the position and the chat supports text, replies, photos, and delivery and read statuses.
6. Notifications work in the background: a persistent connection notification and message notifications with a quick reply from the notification shade.

Wi-Fi and camera (QR scanner) permissions are required. They are requested when creating or joining a room, not at startup.

## Language support

The application supports Russian and English. Russian remains the default and fallback language, and the app language can be selected through Android's per-app language settings. This repository's documentation and project planning files are maintained in English; this does not change the application's Russian UI or remove Russian support.

## Compatibility

- `minSdk 31` — Android 12 or later; `targetSdk 36`.
- Checked on Android API 31 and 36 AVDs. APIs 32–35 and physical devices were not covered by this acceptance run.
- Automatic discovery on a shared network is incompatible between versions 2.3.2 and 2.3.3. Update both devices; entering the host address manually works.
- Protocol 2.4 is incompatible with the published 2.3.3 release. Both devices must be updated for a 2.4 room.

## Published release

### 2.3.3

- The library deduplicates one file available through different URIs (by `sha256`, otherwise by name and size).
- “Recent rooms” keeps a separate row for each room with a short key.
- Chat opens at the latest message. When disconnected, the player chat panel shows “No connection” and disables sending.
- Room lists and the latest session are stored by a background IO actor; each room's message history is stored in a separate encrypted file.
- UDP host discovery is authenticated with HMAC and bound to the response address.
- The QR screen blocks screenshots; the room code is copied to the sensitive clipboard and cleared automatically.
- The R8 release with resource shrinking is about 8.3 MB.
- Release instrumentation runs on API 31 and 36 AVDs. This does not confirm compatibility with every intermediate API or OEM.

**Incompatibility:** automatic discovery on a shared network does not work between 2.3.2 and 2.3.3; update both devices. Manual address entry works. A 2.3.2 guest must be approved again when reconnecting (2.3.3 uses an installation secret). Room history from 2.3.2 is preserved after updating.

## Release 2.4.0

Release 2.4.0 (`versionCode 36`, published 2026-12-16) includes per-room message history, an English interface selectable through Android settings, manual GitHub version checks, and local diagnostics without telemetry. Each room's history is encrypted and kept until the user explicitly clears it. Details and limitations are in the [release notes](docs/releases/2.4.0.md) and [plan audit](docs/reviews/2026-12-15-full-plan-audit.md).

Protocol v4 adds signatures for messages, edits, deletions, reactions, and photo chunks. Both participants need a v4 build to connect with v4. Update both devices; installing over 2.3.3 preserves room history. The previous version's history file is migrated into the room store when that room is first opened. Version 2.3.1 files without a room identifier are not migrated automatically, to avoid showing messages in the wrong room.

See [CHANGELOG.md](CHANGELOG.md) for earlier versions.

## Limitations

- Watching together and chat work without internet access: both phones must be on the same local network (the host's hotspot or a shared router). Manually checking for a new version in Settings contacts GitHub and requires internet access.
- Video is not transferred. The same file must be stored on both devices. The player does not synchronize different files.
- Each room's history is stored separately and encrypted with a key in Keystore.
- Messages and photos are not evicted by count or age. They stay on the device until the user clears history. Available storage is limited by the device's free space; a very large active history uses significant storage.
- A version 2.3.1 file without a room identifier is not migrated because its messages cannot safely be assigned to a specific room.
- Android 12 or later. On Android 13 or later, Wi-Fi permissions are requested when creating or joining a room, not at startup.

## Permissions

The merged manifest has 16 permissions (the source has 17 entries; `WAKE_LOCK` is removed with `tools:node="remove"`; checked against `AndroidManifest.xml`): `INTERNET` (local sockets and user-initiated GitHub version checks), `ACCESS_NETWORK_STATE`, `CHANGE_NETWORK_STATE` (required for `requestNetwork()` on HyperOS), `ACCESS_WIFI_STATE`, `CHANGE_WIFI_STATE`, `NEARBY_WIFI_DEVICES` (Android 13+, `neverForLocation`), `ACCESS_COARSE_LOCATION` / `ACCESS_FINE_LOCATION` (maxSdk 32), `POST_NOTIFICATIONS`, `FOREGROUND_SERVICE`, `FOREGROUND_SERVICE_MEDIA_PLAYBACK`, `FOREGROUND_SERVICE_SPECIAL_USE`, `CAMERA` (QR scanner), `READ_MEDIA_VIDEO`, `READ_MEDIA_VISUAL_USER_SELECTED` (Android 14+, partial access), and `READ_EXTERNAL_STORAGE` (maxSdk 32). The app does not need `WAKE_LOCK`: media3 adds it to the merged manifest, and the source manifest removes it. Wi-Fi permissions are requested when creating or joining a room, not at startup.

## Tests and build

```powershell
cd <repo>
.\gradlew.bat :app:testDebugUnitTest
.\gradlew.bat :app:lintDebug
.\gradlew.bat :app:ktlintCheck
.\gradlew.bat :app:detekt
.\gradlew.bat :app:assembleDebug
.\gradlew.bat :app:assembleRelease
```

Instrumented tests (Compose UI on Android) run on a connected device or emulator:

```powershell
.\gradlew.bat :app:connectedDebugAndroidTest
```

Requirements: JDK 21+ (locally checked with JBR 25; CI uses Temurin 21), Android SDK 37.1 (`compileSdk 37`, minor 1), Java 17 (`jvmTarget`). Release builds require signing configuration outside the repository. By default, it is read from `%USERPROFILE%\.trainchat\secrets\keystore.properties` (Windows) or `~/.trainchat/secrets/keystore.properties`; Gradle fails without it. Ready-to-install builds are on [GitHub Releases](https://github.com/LastBan-D/TrainChat/releases). To install a debug build: `adb install -r app\build\outputs\apk\debug\app-debug.apk`. Testing without physical devices requires Android Emulator 36.5+ and virtualization enabled (AMD SVM / Hyper-V). See [SETUP.md](SETUP.md).

CI triggers, Dependency Review, and CodeQL are listed in [CONTRIBUTING.md](CONTRIBUTING.md#ci-checks). CodeQL currently does not analyze Kotlin 2.5.0; the external blocker and conditions for resuming are documented in the [plan audit](docs/reviews/2026-12-15-full-plan-audit.md) (search for “CodeQL”) and in `.github/workflows/codeql.yml`.

## How it works

- **Shared Wi-Fi:** both phones use one network (hotspot or router). The host is discovered over UDP and communication uses TCP. Speed depends on Wi-Fi; peak throughput has not been measured.
- **QR connection:** v4 contains the port, PSK, name, hotspot SSID/password, and host address. The guest uses `WifiNetworkSpecifier`; if permission is denied, an already configured shared network can be used.
- **Encryption:** PSK + ephemeral ECDH P-256 → HKDF-SHA256 → AES-256-GCM for each frame, using standard JCA.
- **Device identities:** each installation has its own EC P-256 signing key in Keystore. `Hello` proves key ownership; messages, edits, deletions, reactions, and photo chunks are signed. On approval, the host binds the key to the installation; an ID without its key is rejected.
- **Messenger:** text, replies, edits, deletion, copying, captioned photos, typing status, delivery status, and read status.
- **History:** each room persists across restarts in its own encrypted file; the key is stored in Android Keystore.
- **Video:** played from local storage, not sent over the network.
- **Synchronization:** the host publishes a position anchor and the guest adjusts playback speed or position. The qualifying 2026-12-14 run on two API 36 emulators had p95 of 19–67 ms across four runs (calibrated and historical calculations matched); physical devices were not measured. Method, test limits, and traces are in the [report](docs/reviews/playback-2026-12-14-final/README.md).
- **Chat controls:** a separate chat button, badges, and full-screen mode in the player.
- **Background notifications:** foreground service + `MessagingStyle` + quick reply; the channel and notification are `PRIVATE` (message text is hidden on the lock screen).
- **Battery:** liveness check every 3 s (9 s timeout). UDP discovery is used only when the host address is unknown: always on a shared network, and on a hotspot if the gateway cannot be determined.

Development, releases, and documentation are described in the [project plan](PLAN.md). See also the [2026-12-12 review](docs/reviews/2026-12-12-deep-review.md) and [SETUP.md](SETUP.md).

## Repository note

Git history contains one old APK (`dist/TrainChat-0.5.0-wifi-apk`, about 50 MB), committed before binary-file rules were introduced. The current `.gitignore` excludes APKs, but `.git` in a fresh clone is still larger than the source. History rewriting is intentionally avoided because it invalidates hashes in existing clones and tags. If needed, history can be trimmed in a separate decision (for example, with `git filter-repo`).

## License

MIT — see [LICENSE](LICENSE).
