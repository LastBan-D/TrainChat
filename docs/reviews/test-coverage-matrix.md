# TrainChat 2.4.2 — Test coverage matrix

Status legend:
- **covered** — an automated test with behavioral assertions exists at the listed level.
- **pending device** — requires an Android device/AVD (API 31/36); no device attached in this environment.
- **not covered** — no automated test; reason stated.

Levels: **JVM** (JUnit4/Robolectric), **Compose** (Robolectric Compose UI test), **Python** (tooling/acceptance validators), **Instrumentation** (`androidTest`), **Acceptance** (`release_acceptance.py` / `release_matrix.py` on devices).

P0 scenarios (critical) are marked `P0`; all P0 rows must be covered or explicitly blocked by missing device with the reason.

## 1. Connection and rooms

| Priority | Scenario | Level | Test / file | Status |
| --- | --- | --- | --- | --- |
| P0 | QR payload v5 and host key pinning on loopback | JVM | `crypto/PairingPayloadTest`, `connect/ConnectionManagerTest` | covered |
| P0 | Create room on shared Wi-Fi with manual code | Compose | `ui/create/CreateRoomQrCardCoverageTest`, `ui/screens/ScreensStateBranchesTest` | covered |
| P0 | Join via QR v3/v4/v5 and manual room code | JVM / Compose | `crypto/PairingPayloadTest`, `ui/join/JoinComponentsBranchesTest` | covered |
| P0 | Join by manual IP address with validation | Compose | `ui/join/JoinComponentsBranchesTest` | covered |
| P0 | UDP response authentication and simulated discovery | JVM | `net/UdpDiscoveryTest`, `connect/GuestConnectorTest` | covered |
| P0 | Approval accept/reject/timeout | JVM / Compose | `connect/PeerApprovalTest`, `connect/ConnectionManagerTest`, `ui/AppNavHost` approval dialog | covered |
| P0 | Reconnect after Wi-Fi/TCP drop with backoff 1/2/4/8s | JVM | `transport/BackoffPolicyTest`, `transport/BackoffPolicyCoverageTest`, `connect/GuestConnectorTest` | covered |
| P0 | Close room by one / both sides | JVM / Compose | `connect/ConnectionManagerTest`, `ui/screens/ScreensStateBranchesTest` | covered |
| P0 | Identity conflict and wrong PSK rejection | JVM | `connect/SessionHandshakeTest`, `crypto/HandshakeTest`, `connect/ConnectionFailurePolicyTest` | covered |
| P0 | Version / role mismatch rejection | JVM | `proto/MixedVersionHandshakeTest`, `connect/SessionHandshakeTest` | covered |
| P0 | Pin host key (v5 / legacy / stored mismatch) | JVM | `data/SettingsStoreTest`, `connect/ConnectionEstablishment`, `crypto/RoomIdTest` | covered |
| P0 | Restore last session after restart | JVM | `di/SessionRestorePolicyTest`, `data/RoomHistoryRepositoryTest`, `ui/screens/ScreensStateBranchesTest` | covered |
| P1 | Repeat init after startup failure | JVM | `StartupRecoveryTest`, `di/AppGraphCoverageTest` | covered |
| P1 | Pre-auth limiter slot release on cancel | JVM | `connect/PreAuthLimiterTest` | covered |
| P1 | Guest connector gives up on ConnectionRejectedException | JVM | `connect/GuestConnectorTest` | covered |
| P1 | Host subnet check and concurrent session limit | JVM | `net/RoomSubnetTest`, `connect/ConnectionManagerTest` | covered |
| P1 | Wi-Fi permission decisions and retry policy with simulated platform state | JVM | `net/WifiPermissionsTest`, `net/WifiRetryPolicyTest` | covered |
| P1 | Stale join payload after RoomClosed | Compose | `ui/screens/JoinRoomStalePayloadTest` | covered |
| P1 | Reconnect dialog for host / guest history entry | Compose | `ui/screens/ScreensStateBranchesTest` | covered |
| P1 | Live room card readiness toggle and participant roster | Compose | `ui/screens/ScreensStateBranchesTest` | covered |
| P1 | Two-phase N-01 / U-02 acceptance on API 31 & 36 | Acceptance | `tools/release_acceptance.py`, `tools/check_l01_instrumentation.py` | pending device — no AVD/device attached (`adb devices` empty) |

## 2. Chat

| Priority | Scenario | Level | Test / file | Status |
| --- | --- | --- | --- | --- |
| P0 | Send → Sending → Sent → Delivered → Read status progression | JVM / Compose | `chat/ChatRepositoryTest`, `ui/screens/MessageBubbleBranchesTest` | covered |
| P0 | Failed send and retry | JVM / Compose | `chat/ChatRepositoryTest`, `ui/screens/MessageBubbleBranchesTest` | covered |
| P0 | Offline queue auto-retry within session and manual retry for legacy | JVM | `chat/ChatRepositoryTest` | covered |
| P0 | Duplicate suppression and ordering | JVM | `chat/ChatInbox`, `chat/ChatRepositoryTest` | covered |
| P0 | Pagination (`loadOlder`) and retry older history | JVM / Compose | `chat/PagedChatRepositoryTest`, `ui/screens/ChatDockBranchesTest` | covered |
| P2 | 150-message window, older/newer navigation, return to latest, live notifications while browsing, photo retained on disk | JVM | `chat/PagedChatRepositoryTest` | covered |
| P0 | Pending overlay during activation/migration, read/unread/totalCount | JVM | `chat/PagedChatRepositoryTest`, `chat/ChatRepositoryTest` | covered |
| P0 | Edit / delete / reactions (including 64-key limit and rollback) | JVM / Compose | `chat/ChatRepositoryTest`, `chat/PagedChatRepositoryTest`, `ui/screens/MessageBubbleBranchesTest` | covered |
| P0 | Photo header / chunks / incomplete / error / replace | JVM / Compose | `chat/ChatImageStorageTest`, `chat/ImageChunkAssemblerTest`, `ui/screens/MessageBubbleBranchesTest` | covered |
| P0 | History issue overlay (Read/Save/Clear/Switch) with retry | JVM / Compose | `chat/ChatRepositoryTest`, `ui/screens/ScreensStateBranchesTest` | covered |
| P0 | Clear history and clear rooms with confirmation dialogs | Compose | `ui/screens/ScreensStateBranchesTest` | covered |
| P0 | Room switch during in-flight mutations | JVM | `chat/ChatSessionBoundaryTest`, `chat/PagedChatRepositoryTest` | covered |
| P0 | Legacy 2.3.3 / 2.4.0 / 2.4.1 history migration with synthetic fixtures | JVM | `data/LegacyHistoryParserTest`, `data/HistoryRecoveryTest`, `data/MessageStoreTest` | covered |
| P1 | Reply quotes, copy/edit/retry/delete menu, accessibility state descriptions | Compose | `ui/screens/MessageBubbleBranchesTest` | covered |
| P1 | Chat dock states Peek/Half/Full, mark-read when resumed, offline banner | Compose | `ui/screens/ChatDockMarkReadTest`, `ui/screens/ChatDockBranchesTest` | covered |
| P1 | Delivery failure snackbar and pending overlay persistence | Compose | `ui/screens/ChatScreen`, `ui/screens/ChatDockBranchesTest` | covered |
| P1 | Typing indicators and read receipt re-send | JVM | `chat/ChatInbox`, `chat/ChatRepositoryTest` | covered |
| P1 | System events (join/leave/play/pause) | JVM | `di/AppGraph`, `chat/ChatRepositoryTest` | covered |
| P1 | M-01 delivery/read two-phone acceptance | Acceptance | `tools/release_acceptance.py` | pending device — no AVD/device attached |

## 3. Sync / player / media

| Priority | Scenario | Level | Test / file | Status |
| --- | --- | --- | --- | --- |
| P0 | Movie selection via picker and library, revision/SHA identity | JVM | `media/MovieSelectionResolverTest`, `media/MovieProbeTokensTest`, `di/MovieSelectionCoordinatorTest` | covered |
| P0 | Same-revision file replacement starts at 0 and preserves old slot | JVM | `media/MediaPreparationCoordinatorTest`, `data/SettingsStoreTest` | covered |
| P0 | Solo resume and legacy resume-key migration | JVM | `media/MediaPreparationCoordinatorTest`, `data/SettingsStoreTest` | covered |
| P0 | Player prepare / ready / error / release / generation | JVM | `media/PlaybackControllerTest`, `media/MediaReadinessTrackerTest` | covered |
| P0 | Play / pause / seek, clamp position and drift correction | JVM | `sync/SyncEngineTest`, `sync/SyncMathTest`, `di/SyncCoordinatorTest`, `ui/player/PlaybackSyncPolicyTest` | covered |
| P0 | Media mismatch / insufficient metadata / different files labels | Compose | `ui/player/PlayerTopBarTest` | covered |
| P0 | Host / guest commands and remote control guard | JVM | `sync/SyncEngineTest`, `media/RemoteControlGuardTest`, `di/SyncCoordinatorTest` | covered |
| P0 | Audio interruption pause and background pause | JVM | `di/BackgroundPausePolicyTest`, `ui/player/PlaybackSyncEventsCoverageTest` | covered |
| P1 | Library refresh / accessLost / grants / eviction / thumbnails | JVM / Compose | `media/MediaLibraryStoreTest`, `media/MediaLibraryThumbnailInvalidationTest`, `media/ThumbnailLoaderTest`, `ui/screens/ScreensStateBranchesTest` | covered |
| P1 | SAF grant reads, acquisition and release on a background worker | JVM | `media/MediaLibraryStoreCoverageTest`, `media/MediaLibraryStoreTest` | covered |
| P1 | Library search, list/grid toggle, selected marker | Compose | `ui/screens/ScreensStateBranchesTest` | covered |
| P1 | Image compression, media probe, MediaStore scan | JVM | `media/ImageCompressorTest`, `media/MediaProbeTest` | covered |
| P1 | Player screen no movie → library link, chat dock overlay | Compose | `ui/UiSmokeTest`, `ui/screens/ChatDockBranchesTest` | covered |
| P1 | Playback trace / soak on API 31/36 | Instrumentation / Acceptance | `tools/playback_trace.py`, `tools/release_matrix.py` | pending device — no AVD/device attached |

## 4. Notifications / service / UI

| Priority | Scenario | Level | Test / file | Status |
| --- | --- | --- | --- | --- |
| P0 | Foreground service notification and session id refresh | JVM | `service/ChatSyncServiceTest`, `notify/ChatNotificationCoordinatorTest`, `di/AppGraphCoverageTest` | covered |
| P0 | Quick reply: valid / stale / foreign process / wrong room | JVM | `notify/NotificationReplyPolicyTest`, `notify/ReplyReceiverTest`, `di/AppGraphCoverageTest` | covered |
| P0 | Notification disconnect action only for current session | JVM | `notify/SessionActionReceiverLogicTest`, `di/AppGraphCoverageTest` | covered |
| P0 | Cancel notification on read / session end | JVM | `notify/ChatNotificationCoordinatorTest`, `notify/ChatNotifierTest` | covered |
| P0 | Privacy: VISIBILITY_PRIVATE, show-text setting, FLAG_SECURE, sensitive clipboard | JVM | `notify/ChatNotifierTest`, `ui/util/SecureUiClipboardTest`, `ui/util/SecureUiClipboardBackgroundTest` | covered |
| P0 | N-01 keyguard privacy on API 31/36 | Acceptance | `tools/release_acceptance.py`, `tools/check_l01_instrumentation.py` | pending device — no AVD/device attached |
| P1 | POST_NOTIFICATIONS permission rationale and retry | Compose | `ui/AppNavHostBranchCoverageTest` | covered |
| P1 | Home / Create / Join / Rooms / Library / Player / Chat / Settings / Diagnostics screens | Compose | `ui/UiSmokeTest`, `ui/screens/ScreensStateBranchesTest`, `ui/components/TcComponentsBranchesTest`, `ui/join/JoinComponentsBranchesTest`, `ui/create/CreateRoomQrCardCoverageTest` | covered |
| P1 | App navigation decisions (initial route, open chat, session end) | JVM | `ui/SessionEndDeciderTest`, `ui/AppNavHostBranchCoverageTest` | covered |
| P1 | RU/EN locale parity and placeholders | Python | `tools/check_locales.py`, `ui/LocaleResourcesTest`, `notify/FallbackLocalizationTest` | covered |
| P1 | Text contrast and basic Compose semantics | Compose | `ui/theme/AccessibilityContrastTest`, `ui/UiSmokeTest`, `ui/components/TcComponentsBranchesTest` | covered |
| P1 | Clipboard: room code copy + background/timer clear | JVM | `ui/util/SecureUiClipboardTest`, `ui/util/SecureUiClipboardBackgroundTest`, `ui/create/CreateRoomQrCardCoverageTest` | covered |

## 5. Network / security / compatibility

| Priority | Scenario | Level | Test / file | Status |
| --- | --- | --- | --- | --- |
| P0 | Simulated socket timeouts, partial frames, close and cancellation | JVM | `net/TcpLinkTest`, `net/TcpServerTest`, `net/TcpOwnershipTest` | covered |
| P0 | UDP discovery HMAC and malformed responses | JVM | `net/UdpDiscoveryTest` | covered |
| P0 | Handshake, E2E channel, signing and authorship verification | JVM | `crypto/HandshakeTest`, `crypto/SecureChannelTest`, `crypto/MessageSignerTest`, `chat/ChatSigningTest` | covered |
| P0 | 2.4.2 ↔ 2.4.2 256-bit signing domain | JVM | `proto/MixedVersionHandshakeTest`, `crypto/RoomIdTest`, `chat/ChatSigningTest` | covered |
| P0 | 2.4.2 ↔ 2.4.0/2.4.1 legacy domain both upgrade orders | JVM | `proto/MixedVersionHandshakeTest`, `chat/SwitchableTransportTest` | covered |
| P0 | Synthetic 2.3.3 single-file history migration to sharded storage | JVM | `data/HistoryRecoveryTest`, `data/BoundedRoomStoreTest`, `data/LegacyHistoryParserTest` | covered |
| P0 | Reject keyless / unsigned / substituted frames | JVM | `crypto/PairingPayloadTest`, `crypto/PairingPayloadFuzzTest`, `proto/MessageSessionTest`, `chat/SwitchableTransportTest` | covered |
| P0 | U-02 mixed-version two-phone exchange on API 31/36 | Acceptance | `tools/release_acceptance.py` | pending device — no AVD/device attached |
| P1 | Pre-auth rate limiting and subnet checks | JVM | `connect/PreAuthLimiterTest`, `net/RoomSubnetTest` | covered |
| P1 | Encrypted file format corruption, quarantine and tmp recovery | JVM | `data/EncryptedFileFormatTest`, `data/MessageStoreTest`, `data/BoundedRoomStoreTest`, `data/CipherDecryptingInputStreamTest` | covered |
| P1 | Release acceptance tooling (producer ↔ validator) | Python | `tools/test_release_matrix.py`, `tools/test_release_acceptance.py`, `tools/test_l01_instrumentation.py` | covered |
| P1 | L-01 soak/storage and process death smoke on API 31/36 | Acceptance / Instrumentation | `tools/process_death_smoke.py`, `tools/release_matrix.py` | pending device — no AVD/device attached |

---

## Scope of automated checks

The 72 covered rows describe specific assertions. Six additional rows await device runs. Real hotspot setup, LAN discovery across two phones, Android permission prompts, audio focus interruptions, accessibility at large font sizes and migration of released APK data with Android Keystore still require device verification.

## Coverage counters and device limitation

The table above tracks behavioral scenarios. Historical JaCoCo results are in
[`2026-12-24-test-coverage-pass.md`](2026-12-24-test-coverage-pass.md).
To reproduce the coverage gate and print the counters for each Kotlin package, run these commands from the checkout root.

```powershell
.\gradlew.bat :app:createDebugUnitTestCoverageReport
python tools/check_coverage.py app/build/reports/coverage/test/debug/report.xml --by-package `
  --minimum-line-coverage 80 --minimum-branch-coverage 80 --minimum-instruction-coverage 80 `
  --minimum-method-coverage 80 --minimum-class-coverage 80 --minimum-complexity-coverage 80
Get-FileHash app/build/reports/coverage/test/debug/report.xml -Algorithm SHA256
```

An earlier local snapshot of `integration/2.4.2` based on `0615b89` passed 1,795 JVM/Robolectric tests and
132 Python tests. The JaCoCo results were LINE 94.52%, BRANCH 83.74%, INSTRUCTION 92.78%, METHOD 93.04%,
CLASS 94.27%, and COMPLEXITY 80.34%. The local archive
`build/reports/review/trainchat-p1p2-coverage.zip` contains the XML, package counters, and test counts.
The SHA-256 of `report.xml` is `9aac41f9cc1759bbe9f5c46010a7594347330d8b20051c8d099f0084e9462b8e`.

No AVD or physical device was connected (`adb devices -l` reported an empty list). Consequently all
instrumentation (`app/src/androidTest`), two-phase N-01 fixtures, mixed-version `release_acceptance.py`,
`process_death_smoke.py`, `playback_trace.py` and full L-01 soak rows are marked **pending device** and are
not reported as passed.
