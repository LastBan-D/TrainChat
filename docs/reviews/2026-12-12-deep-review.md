# TrainChat - deep technical review, 12/12/2026
Status: review completed. The code has not changed; all statements below were verified by reading files, checking `git`, running locally, and consulting the GitHub Actions API.
## 0. Methodology
- Read all production code `app/src/main` (about 14,000 lines Kotlin),
manifest, Gradle configuration, ProGuard rules, CI.
- Read all 45 files in `app/src/test` (44 with `@Test`), counted `@Test`
(295).
- Checked `git status --ignored`, `git ls-files`, history of all objects,
branches, tags, commit messages.
- Executed locally `:app:testDebugUnitTest :app:lintDebug` - 295 tests,
0 crashes, lint without errors.
- Tested via GitHub API CI runs: `c0f0ac6` - success,
`c365655` (HEAD) - failure: `ConnectionManagerTest > closing a stale
established attempt keeps the live session` completed
`TimeoutCancellationException`. This may be flaky, but it has not been established whether the failure is flakiness or a regression. H1 starts by reproducing it.
- Not tested: behavior on physical phones, Play Console, real Wi-Fi bandwidth, private GitHub repository settings (description, topics), or notification behavior on the lock screen.
## 1. Brief summary
The project is in good condition for stage 2.3.3: crypto core, protocol and
history saving are done carefully, 295 unit tests are green, lint is clean,
release 2.3.3 was built and published, and no secrets are present in git history. After the 12/12 audit, real defects were corrected (history quarantine, QR scanner race,
unlimited dedup sets, address validation).
At the same time, the review found three things that cannot be left in the current form:
1. **CI on HEAD is red** due to a timeout test failure with real TCP-
sockets. Documentary commit `c365655` crashed, although it did not change the code.
The nature of the crash has not been proven; this undermines the credibility of CI and the
“CI is green” claim.
2. **Two remote DoS vectors:** exhaustion of 8 pre-auth slots by any client
on the LAN and inflating `seenReactions` with reaction identifiers to OOM.
3. **Documents differ from facts:** README requires JDK 25, and CI collects
at 21; the plan says “There are no Compose UI tests”, although there are 9 Robolectric-
Compose tests; the plan says "APK is not in git" although the 50MB APK remains in
history; in the notes 2.3.1 the commit SHA and device serial numbers remain.
## 2. Critical and high problems
| # | Priority | File | Problem | Consequence |
|---|-----------|------|----------|------------|
| 1 | **blocker (security)** | `chat/ChatRepository.kt`, `onReaction` | There is no length check for `messageId` and `senderId` before adding the key to `seenReactions`. The key `senderId|messageId|emoji` falls into the limited set (4096) before checking that the message exists. | Any participant in the room sends 4096 reactions with id of ~64 KB → hundreds of megabytes in the heap → OOM of the process. The participant already has a PSK. |
| 2 | **blocker (security)** | `connect/ConnectionManager.kt`, accept-loop | Slots `MAX_CONCURRENT_SESSIONS=8` are occupied by any TCP client before authentication; The first frame is waited for up to 10 s, ECDH keys are generated before the PSK is checked. | A client without PSK opens 8 connections and re-opens them every 10 seconds - legitimate guests are refused. DoS throughout the LAN. |
| 3 | **high** | `.github/workflows/ci.yml`, tests | 15 tests use real sockets/`Dispatchers.Default`/`delay(3_500)`; most `ConnectionManagerTest` bind fixed port 8988. | CI is unstable: HEAD `c365655` fell due to timeout; needs to be reproduced and stabilized, otherwise repetitions mask real regressions. |
| 4 | **high** | `crypto/SecureChannel.kt`, `decryptLoop` | On an AEAD error, the channel sets `Failed`, but continues with `collect`, silently discarding frames; `raw`/`frames` are not closed, the session is not notified. | After one broken frame, the chat becomes one-way, the UI shows “Connected” for up to 9 seconds, messages are lost without status. |
| 5 | **high** | `data/SettingsStore.kt`, `connect/ConnectionManager.kt` | `authToken` — install-wide bearer-secret, not rotated; the host sends its token to each guest in `Hello` before approve. | String leak = eternal tacit approval on all hosts where the token was seen; The host token is revealed to the unverified guest. |
| 6 | **high** | `chat/ChatRepository.kt`, sending/receiving photos | `splitByUtf8Bytes` goes character by character and allocates a string to a character; photo assembly `slots.joinToString` (up to 2 MB) is performed on the calling thread, often Main. | Jank/ANR when sending and receiving photos. |
| 7 | **high** | `data/RoomHistoryRepository.kt`, `writeLocked` | If `renameTo` is unsuccessful - direct `file.writeBytes(encrypted)`; in `finally` tmp is deleted. | Failure in the middle of recording = loss of all room history, PSK and Wi-Fi passwords; tmp is not saved as a single copy. |
| 8 | **high (docs)** | `README.md`, `PLAN-2026-12-12.md`, `docs/releases/2.3.1.md` | README: JDK 25 at CI 21; “PRIVATE notifications” for channel `VISIBILITY_PUBLIC`; “20–50 Mbit/s” without metering. Plan: “CI green”, “No Compose UI tests”, “APK not in git”. Notes 2.3.1: Commit SHA and serials. | Documents lose credibility; privacy of notifications is stated more strongly than implemented; PII in release notes. |
## 3. Code: architecture and technical debt
### 3.1 Layers and dependencies
- `chat/ChatRepository.kt` depends on `data.MessageStore`, and `data/MessageStore.kt`
depends on `chat.ChatMessage`. There is no batch cycle, but the domain model lies in
`chat`; its place is `data`/`domain`.
- `connect/ConnectionManager.kt` imports `chat.SwitchableTransport` and
itself owns the chat transport. The connection should send out `Link`, and the room transport
should gather above.
- `crypto/SecureChannel.kt` and `Handshake` use `proto.Role`; cryptography
does not need a protocol enum.
- UI calls singletons (`AppGraph`, `MovieLibrary`, `SettingsStore`,
`MediaLibraryStore`) directly from compozables; there is no ViewModel/state-holder,
so there is no preview and it is difficult to test. From here `!!` to `PlayerScreen`.
### 3.2 God classes
| Class | String | What to take away |
|-------|-------|-------------|
| `ui/screens/PlayerScreen.kt` | 1110 | `PlaybackSyncController`, `PlayerNotificationController`, `ChatDock`, `PlaybackPositionStore`; `Player.Listener` - from compozable to controller. |
| `connect/ConnectionManager.kt` | 1091 | `RoomSessionController`, `HostAcceptor`, `GuestConnector`, `LivenessMonitor`, `ConnectionFailureMapper`. |
| `chat/ChatRepository.kt` | 1077 | `ChatStateStore`, `IncomingReducer`, `ImageAssembler`, `ChatPersistence`. |
| `di/AppGraph.kt` | 720 | `MovieSelectionController`, `PlaybackSyncCoordinator`, `SessionForegroundController`; Leave only wiring in DI. |
| `ui/screens/ChatScreen.kt` | 732 | `MessageList`, `MessageBubble`, `Composer`, state-holder. |
| `ui/screens/JoinRoomScreen.kt` | 514 | `JoinPermissionGate`, `JoinMethods`, `StatusPanel`. |
### 3.3 Competition and network

- `net/TcpLink.kt`: `frames.receiveAsFlow()` is a single-consumer, and KDoc promises
several subscribers. The second collector will “eat” frames.
- `net/WifiNetwork.kt`: `available`/`currentNetwork` - ordinary fields, written from the
callback stream `ConnectivityManager`, read from Main without `@Volatile`.
- `connect/ConnectionManager.kt`: transient handshake error
is determined by substrings of Russian messages (“timeout”, “closed”).
Typed exceptions are more reliable.
- `connect/ConnectionManager.kt`: `DiagnosticsLog.add("UDP-ответчик запущен")`
is written before `bestEffort { UdpDiscovery.respond(...) }`; bind error
is swallowed.
- `di/AppGraph.kt`: `deviceId = UUID.randomUUID()` on the process, although
`Hello.deviceId` is declared stable. After restarting editing/deleting
old messages are rejected, the authorship in the history is changed.
- `chat/ChatRepository.kt`: `clear()` does not clear `seenReactions` (in
`switchRoom` clears); `markRead` sends one ack per message (up to 4096).
- `chat/ChatRepository.kt`: owner check during edit/delete works
only if both have `senderId != null`; legacy messages without senderId can
be edited by anyone.
### 3.4 Cryptography
- `SecureChannel`: `psk` is stored in a field and is not reset after the keys are output.
- `CryptoPrimitives.decodePublicPoint` does not explicitly check that the point lies on the
curve; relies on the provider.
- Nonce counter is not checked for overflow/exhaustion in tests.
- `MessageCodec` only catches `Exception`; pathologically nested CBOR up to
64 KB can give `StackOverflowError`, which is not caught.
### 3.5 Data
- `MessageStore` and `RoomHistoryCipher` - two almost identical Keystore-GCM-
cipher; `history.enc` doesn't have AAD/magic, `room_history.enc` does.
- `MessageStore.commit`: if rename fails, deletes main file and repeats
rename; `fsync` no; tmp is not read at the next start.
- `RoomHistoryRepository`: `Channel.UNLIMITED`; when the channel is closed the task
executed on the caller's thread (maybe Main with a Keystore/file).
- `RoomHistoryRepository.initAsync`: `remember/saveSession` when `!initialized`
silently exits - a room created immediately after the start may not get into
history.
- `MediaLibraryStore.persist()` serializes the entire JSON (up to 100 records) and
makes `apply()` on the caller's thread, often Main.
### 3.6 Performance
- `PlayerScreen`: `positionMs/durationMs/isPlaying/syncErrorMs` are read in the root of
composable and updated every 500 ms; `ChatMessage` without `@Immutable` and with
`Map` → not skippable. The entire screen is invalidated twice per second.
- `QrCode`: ZXing + `IntArray 720²` + `Bitmap` in `remember` on the stream
composition.
- `DiagnosticsScreen`: enumeration `NetworkInterface` on Main once per second;
`DiagnosticsLog.add` copies a list of 200 elements per line.
- `proguard-rules.pro`: `-keep` for all Media3/ZXing/`android.security.keystore`
effectively disables compression of these libraries.

### 3.7 Dead code
`fileSha256` in `Hello/Welcome/MediaUpdate` is not filled in or read anywhere;
`Keepalive` is not sent; `flushNow()`, `RemoteControlGuard.clear()`,
`MediaLibraryStore.add()` are used only by tests.
## 4. Tests
### 4.1 What is confirmed
- 295 `@Test` in 44 files, `app/src/androidTest` is missing.
- Strengths: `MessageStore` (18 tests, quarantine/threshold/rename),
`RoomHistoryRepository` (14), `ChatRepository` (53), `PairingPayload` (14 +
fuzz), `SyncEngine` (15 + 7), `SecureChannel`/`Handshake`/`HKDF`.
- No `@Ignore`, `assumeTrue`, `assertTrue(true)`; history tests check
for correct branches `resetKey` (0/0/1/0/0).
### 4.2 Spaces
| Region | Space |
|---------|--------|
| `PlayerScreen.kt` (1110) | 0 tests: sync, chat dock, fullscreen, player errors. |
| `AppGraph.kt` (720) | 0 orchestration tests: `restoreLastSession`, `selectPickedMovie`, `ensureMovieSha`, `sendFromNotification`. |
| `notify/*`, `ChatSyncService` | 0 functional tests, only manifest flags. |
| `WifiHotspotController` / `WifiConnector` | 0 tests. |
| `MessageSession` | No `Welcome`, `MediaUpdate`, reception `ProtocolError`, field trimming, `close()`, idempotency `start()`. |
| `SettingsStore` | The test only checks top-level `shouldClearMovieName`; store(audioOffset, powerSaving, installToken, resumePosition) itself is not covered. |
| `UiSmokeTest` | 9 Compose tests, but without `assert*`: only the presence of nodes is checked. |
| `Formatters` | 4 out of 5 functions are not tested. |
| `MediaLibraryStore` | There is no test for broken JSON in prefs, `MAX_ITEMS=100`, sorting. |
| Borders | No 65,535/65,536 for frame, maximum text length, nonce exhaustion. |
| IPv6 to TCP/UDP | Payload can do IPv6, transport - no tests. |
| Real Keystore | `KeyPermanentlyInvalidatedException` only through fakes. |
### 4.3 Fragile tests
1. `ChatRepositoryTest > empty history outcome does not block saving` —
`delay(3_500)` and hard `assertEquals(1, ...)`.
2. `ChatRepositoryTest > switching rooms does not overwrite previous history` —
`delay(3_500)`, risk of false success.
3. `ChatRepositoryTest > message sent during history load is merged not lost` —
`Thread.sleep(300)` + `CountDownLatch` + real streams.
4. `ConnectionManagerTest` (14 tests) - real sockets, fixed port
8988, timeouts 5–10 s.
5. `MultiUserIntegrationTest` - 3 managers, `withTimeout(20_000)`, several
reconnect phases.
## 5. Repository and documentation
### 5.1 What's in order
- `.gitignore` closes build, IDE, secrets, APK; `keystore.properties`,
`trainchat-release.jks`, `local.properties`, `dist/` are not tracked.
- There are no secrets in the story (`git log -S'PRIVATE KEY'`, `-S'storePassword='` are empty).
- `LICENSE` - correct MIT, `Copyright (c) 2026 LastBan-D`.
- 16 effective permissions in the merged manifest (17 nodes, `WAKE_LOCK` with
`tools:node="remove"`); README agrees.
- Branches `feature/2.3.2` and `feature/2.3.3` are completely merged into `master`;
there are no unfrozen changes; tag `v2.3.3` → `98e644c`.
- APK 2.3.3 - 8,299,511 bytes, README “~8.3 MB” agrees.
- Commit messages are mostly meaningful, the story is linear.
### 5.2 Finds
| Priority | Finding |
|----------|---------|
| high | In the git history there remains APK `dist/TrainChat-0.5.0-wifi-apk` for 50,176,722 bytes (`85a4e4c`, deleted in `950b096`). Not currently tracked, but `.git` is bloated and the plan states "APK is not in git". |
| high | README requires JDK 25, CI builds on Java 21; toolchain is not fixed in Gradle. |
| medium | README is incomplete: no screenshots, no Usage section, no release-APK installation, no compatibility, no contribution, no badges. |
| medium | CI: unit + lint only; no release build, `androidTest`, ktlint/detekt, CodeQL, dependency-review, `permissions`, `concurrency`, wrapper-validation. Actions - Node 20th generation; GitHub is already writing warnings and forcing them to run on Node 24. |
| medium | No `SECURITY.md`, `CONTRIBUTING.md`, `CODEOWNERS`, issue/PR, `dependabot.yml` templates. For an application with its own cryptography, SECURITY.md is especially needed. |
| medium | No `.gitattributes`: `gradlew` in CRLF working tree; need `gradlew text eol=lf`, `*.bat text eol=crlf`, `*.jar binary`. |
| medium | Notes 2.3.1: The SHA of commit `42eef2e` and the Samsung/Xiaomi serials remain, although RELEASE.md prohibits SHA, and the serials prohibit PII. |
| low | README "20-50 Mbps" is not confirmed by anything. |
| low | In the previous version of the plan 12.12 - “factual Data” with a capital “D” (corrected when rewritten). |
| low | `docs/releases/2.3.3.md` promises “Try again”, UI says “Repeat”. |
| low | “E-b” is not deciphered in any document. |
| low | `CHANGELOG.md` no dates; release notes 2.3.2/2.3.3 without date, 2.3.1 with date. |
| low | `master` contains 2.4 fixes, but `versionName` is still 2.3.3; The "version bump by separate commit" process is not followed. |
| low | 163 commits, none signed; tags `v1.6.0`–`v2.1.7` lightweight. |
## 6. Plan 12.12 versus fact

| Plan item | Fact | Status |
|------------|------|--------|
| CI fixed, green | `c0f0ac6` - success; `c365655` (HEAD) — timeout failure | partially |
| 295 tests, 0 crashes, lint without errors | verified locally | completed |
| There are no Compose UI tests as a class | there are 9 Robolectric-Compose tests (`UiSmokeTest`), but smoke-level | incorrect |
| Secrets and APKs are not in git | there are no secrets; APK not tracked, but 50MB blob in history | incorrect for history |
| Notes 2.3.1 cleared versionCode/SHA | Commit SHA and serials remain | incorrect |
| `resetKey` does not delete a working key | implemented and covered by tests | completed |
| `BoundedStringSet` protects against flooding | protects id/ack, but not `onReaction` | partially |
| `hostAddress` is validated | implemented for QR and manual input | completed |
| QR race fixed | `AtomicBoolean disposed` + checks | completed |
| `history.enc` in quarantine | implemented; the key is not touched if the tag is broken | completed |
| 2.4: signed identities | not started | moved |
| 2.4: AAD for `history.enc` | not started | moved |
| 2.4: `TcpServer` in the room network, notification channel | not started | moved |
| 2.4: Compose UI tests, Node 24, release in CI | not started | moved |
| 2.4: API 31–35 | not started | moved |
| 2.4: refactoring god classes | not started | moved |
## 7. Priority recommendations
### High - before any new features
1. **Stabilize CI.** Remove fixed port 8988, replace
`delay(3_500)`/`Thread.sleep` with virtual time, move real
socket tests to a separate tag/task, add `@Timeout`, load
`test-results/**` and `reports/**` when falling. Criterion: three green runs of
in a row, including docs-only commit.
2. **Close OOM via reactions.** Check `messageId.length <= 128` and
`senderId.length <= 128` before adding a key; add key only if
message is found; tests for 4096 unknown ids and maximum length.
3. **Close pre-auth DoS.** IP limit, separate pre-auth pool, first frame
in 1–2 s, failure before ECDH-keygen; move the limiter to a pure class and cover
with tests.
4. **Make `SecureChannel` fail-closed.** If AEAD fails, close `raw` and
`frames`, notify `MessageSession`; broken frame test.
5. **Correct documents.** JDK 21+/25, “16 in the merged manifest”, remove
“PRIVATE notifications” until the channel is corrected, remove/justify
“20–50 Mbps”, fix “CI green”, “No Compose UI tests”,
“APK not in git”; clear notes 2.3.1.
6. **Update CI actions.** `checkout@v7`, `setup-java@v6`,
`android-actions/setup-android@v4`, `gradle/actions/setup-gradle@v6`,
`upload-artifact@v7`; `permissions: contents: read`, `concurrency`,
cache taking into account lockfiles and verification-metadata.
### Medium
1. Transfer photo assembly and base64 cutting to `Dispatchers.Default`; replace
character-by-character cutting with `chunked`.
2. Make the `RoomHistoryRepository` entry atomic: do not write directly to the
main file, save tmp as a single copy, add `fsync`.
3. `authToken`: do not send host token, do per-host/rotating,
bind to installation; reconnection tests.
4. `WifiNetwork`: `@Volatile`/`StateFlow` for `available`/`currentNetwork`.
5. `PlayerScreen`: move the 500 ms tick to a separate compose/state-holder,
`@Immutable` for `ChatMessage`.
6. Tests: `SettingsStore` (real store), `Formatters`, `MessageSession`,
broken JSON in `MediaLibraryStore`, asserts in `UiSmokeTest`.
7. Place the lines in `strings.xml`.
8. Add `SECURITY.md`, `CONTRIBUTING.md`, `.gitattributes`, templates,
`dependabot.yml`; expand `.gitignore` (`Thumbs.db`, `.vscode/`, `*.pem`,
`*.key`, `.env*`).
9. README: badges, screenshots, APK installation, usage, compatibility,
tests/build.
### Low
1. Clean ProGuard (remove wide `-keep`, `android.security.keystore`).
2. Remove dead `fileSha256`, `Keepalive`, `flushNow()`, `add()`,
`RemoteControlGuard.clear()` or use them.
3. `QrCode` - `produceState` + `Dispatchers.Default`; `DiagnosticsScreen` - IO
and throttling.
4. Run API 31–33 on emulators; add `androidTest` and emulator-runner
to CI; check notifications on lockscreen.
5. Sign tags/commits; unify annotated tags.
6. Decide the fate of a 50 MB APK in history - only with separate consent
(rewriting history and force-push).
## 8. What was done well
- Pure abstraction `FrameChannel`: protocol and chat do not know about encryption.
- Single socket reader, limited queues, watchdog records,
read-timeout only on handshake.
- PSK-HMAC + ephemeral ECDH + HKDF-SHA256, separate keys per direction,
AES-256-GCM with nonce counter, `MessageDigest.isEqual`, explicit `FAIL`.
- UDP: HMAC with source address binding and constant-time comparison.
- History: non-exportable Keystore key, AAD+magic+legacy for rooms, quarantine
of a damaged file, `HistoryLoad.Error` prohibits writing, tmp+rename.
- `generation`-counters, `peerJobs`, `bestEffort`, limits memory
(`MAX_TRACKED_IDS`, `capImageMemory`, `compactImages`).
- Manifest: `allowBackup=false`, `dataExtractionRules`, `FLAG_SECURE` on QR,
sensitive-clipboard, `exported=false`, immutable PendingIntent, without
`WAKE_LOCK`.
## 9. Evidence
- Local: `:app:testDebugUnitTest :app:lintDebug` → 295 tests, 0 failures,
0 errors, 0 skipped; `BUILD SUCCESSFUL`.
- CI `c0f0ac6`: success.
- CI `c365655` (HEAD): failure, `ConnectionManagerTest > closing a stale
established attempt keeps the alive session`, `TimeoutCancellationException`.
- `git cat-file -s 731a62a2...` → 50,176,722 bytes (`dist/TrainChat-0.5.0-wifi-apk`).
- `dist/TrainChat-2.3.3-release.apk` → 8,299,511 byte.
- `AndroidManifest.xml`: 17 `<uses-permission>`, of which `WAKE_LOCK` with
`tools:node="remove"` → 16 effective.
