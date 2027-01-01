# TrainChat changelog

Entries from 2.3.2 onward are added after checks on two emulators (physical devices are a separate decision). Release notes are in `docs/releases/`, review reports are in `docs/reviews/`, and the release procedure is in `RELEASE.md`.

## Unreleased · BLE branch

- Rooms use Bluetooth LE advertising, scanning and L2CAP CoC. Install the same branch build on both devices. Old Wi-Fi fields remain readable for local history.
- Nearby devices access replaces Wi-Fi setup. QR and manual room codes remain available. Failed frame writes close the stream.
- Power saving uses a 90–120 ms smooth correction range during playback and resets the correction after four seconds. Periodic progress saves stop on pause.
- See [test coverage and remaining checks](docs/ble-architecture.md#evidence). The versioned entries below describe their original release lines.

## 2.4.5 · build 43 · in preparation

See the [2.4.5 release notes](docs/releases/2.4.5.md). The latest published stable version remains 2.4.4 (42) until the candidate passes the required release checks.

- Confirmed and closed the reviewed reliability issues around video verification, media-library scan errors, local Wi-Fi updates, stale notification replies, photo input snapshots, and post-replacement directory sync reporting.
- MediaStore discovery now combines both collections before applying its result limit. Update checks read `versionCode` from release notes for the published `-release.apk` naming format.
- Removed the redundant `WAKE_LOCK` manifest-removal directive and fixed the remaining reported lint/Compose signature warnings.
- Updated APK verification for Media3's merged `WAKE_LOCK` permission in build 43; older releases keep their 16-permission manifest check.

## 2.4.4 · build 42 · published stable release

The [2.4.4 release](docs/releases/2.4.4.md) is published at tag `v2.4.4` and supersedes internal build 41.

- Rooms accept one guest identity per host session. Outgoing text, photos, edits and quick replies stay bound to the intended peer.
- Recovery advances through filtered pages and checkpoints read boundaries before merging new messages.
- Library load failures can be retried. Playback restores the exact saved position after delayed content verification and preserves local audio pauses across reconnects.

- Chat deletion retries retain an encrypted durable intent and target the exact saved peer identity. Diagnostics no longer copy raw exception messages or full Wi-Fi security stack traces.
- Chat and player UI fixes cover failed dock retries, calendar-day labels, changed library URIs with matching metadata, playback keep-awake updates, resumed session state, update-check cleanup, and QR callback recovery.
- Connection transport ports and playback/lifecycle bindings reduce UI-to-network coupling while preserving the existing connection and playback paths.
- Guava is pinned to 33.8.0-android with updated dependency locks and SHA-256 verification metadata; compatibility and final CI/build checks are still being verified.

## 2.4.3 — published stable release

TrainChat 2.4.3 (`versionCode 40`) is published at tag `v2.4.3`; see the [GitHub Release](https://github.com/LastBan-D/TrainChat/releases/tag/v2.4.3) and [release notes](docs/releases/2.4.3.md).

- Replies and edits remain bound to the correct message while older chat pages load; stale replies are not sent as standalone messages.
- Delivery/read status is corrected when a recipient opens the chat, and cancel/save restores the draft with its selected reply.
- Emoji length handling, the player chat dock's latest message, library content fingerprints, persisted viewing positions, and manual update version parsing were corrected.
- Library document access is retained until changes commit. Release and installation details are in the linked notes.

## 2.4.2 — bounded history and release hardening

Historical scope statement from 2026-12-23: at that time 2.4.2 (38) was described as the final planned bug-fix update, later superseded by the published 2.4.3 and the follow-up work above. See the [release notes](docs/releases/2.4.2.md) and [historical acceptance plan](PLAN.md#5-release-decision-and-handoff).

- Bounded encrypted per-room history: manifest, immutable encrypted chunks and content-addressed encrypted photo attachments; 50-message initial page and on-demand older pages in Chat and the Player chat dock with scroll preservation; incremental record commits for edits, deletes, reactions and read state; bounded decoded bitmap caches for chat photos and library thumbnails (4 MiB each).
- Streaming migration for 2.3.3 single-file and 2.4.0/2.4.1 per-room snapshots with staging, per-record/per-attachment verification and atomic commit; source files stay intact on migration failure and retry safely.
- Accepted chat messages are durably stored in an encrypted per-room pending file when history is unreadable; retry merges by message identity, rejects unsent/unacknowledged messages when the pending write fails, and clear removes pending and staging files.
- Library refresh revalidates video fingerprints. Selected and retained documents keep their read grants. Malformed GitHub version numbers display an invalid-response status.
- Player reattaches its view and remote anchor collection after system Stop; sync commands and anchors are gated by media match while local playback remains usable.
- Notification quick replies are bound to the originating room and process; stale or contextless actions are rejected while new replies still work. Missing participant/video names use RU/EN resources.
- A join made right after a cold start keeps its connection: a socket read that outlived the pre-auth handshake deadline no longer closes the established session about ten seconds after Hello, so the first attempt waits for the host decision and retries as designed. A timeout in the middle of a frame resumes that frame instead of losing its already-read header or payload.
- Acceptance tooling validates schema 6 reports uniformly for direct, combined and pre-tag paths: per-phase/per-role upgrade identities and data items, timed distributed soak exchanges and PSS/PID cadence coverage, QR/stale-reply debug fixtures, L-01 storage numbers (including legacy migration) against `tools/acceptance_policy.json` through one strict instrumentation parser, real play/pause transitions and paused distributed seeks with observed states and idle positions for P-01/N-01, player-instance identity for replacement frames, delivery and read confirmations for M-01, keyguard privacy evidence bound to the TrainChat notification card with restored settings, plus `release_build_record.py` isolated build/before/finish with filesystem-timestamp tolerance and mandatory build-record/acceptance inputs to `release_manifest.py create` for future releases (excluded from the 2.4.2 tag with R-03). `release_manifest.py verify-tag` also verifies the plain-text annotated 2.4.2 tag record (commit, version, certificate, APK SHA-256/bytes, AAB/mapping) and `create` re-hashes the local build log; `check_l01_instrumentation.py --verify` consumes the standalone L-01 provenance JSON, and combined partial L-01 reports no longer poison storage with a missing-component reason.
- Compatibility and media trust: 2.4.2 sends both the legacy 32-bit `keyProof` and the 256-bit `keyProofV2` in `Hello` (invalid `keyProofV2` is rejected without legacy fallback), fixing the signing domain per session (256-bit for 2.4.2↔2.4.2, legacy 32-bit with 2.4.0/2.4.1 peers). `MessageSession` no longer applies `MediaUpdate`/`Welcome` to peer media; media updates only after transport signature verification, legacy `Hello` media stays untrusted until an authenticated `Welcome` or signed `MediaUpdate`, and only a peer fixed as legacy (2.4.0/2.4.1) may send an attributed advisory unsigned `MediaUpdate`.
- Follow-up review fixes: content-identity resume keys (`uri + revision + content SHA-256`) with legacy-key migration and same-revision replacement protection; offline messages queued with a null peer key are retried automatically within the current session boundary; activation re-reads the fresh pending overlay and keeps pending recovery across failed migration retries; paged overlays stay delta-only with correct order/unread/total counts, tombstones in `loadOlder`, and authoritative rollback of failed reactions; corrupt sharded manifests recover from `.tmp`/`.bak`; room pins use the 256-bit signing id with legacy fallback; per-URI thumbnail invalidation, ChatDock mark-read/photo preview, insufficient-metadata/drift labels, pause-hold/anchor hardening, sensitive-clipboard background clearing, transient EOF-before-Hello classification, listening-socket/phantom-Leave/pre-auth-slot cleanup and isolated secure-channel teardown are covered by new JVM/Robolectric tests (see the [historical verification report](docs/reviews/2026-12-24-242-review-remediation.md)). Device acceptance/soak evidence on the final tag commit is still required and is not claimed by the local run.
- Interrupted history migration cannot lose an active staging directory to a concurrent cleanup: staging is registered before it becomes visible, and only canonical v4 UUID staging names are treated as the app's own.
- Guest Wi-Fi recovery no longer depends on UDP discovery alone: after repeated failed attempts the guest first retries the host address from the room code, then re-discovers. Messages queued while offline are sent once the same room reconnects. The acceptance runner was hardened in the same pass (last-bubble status binding, full-Chat read gate, verified composer clearing, single-dump navigation, synchronized keyguard media attempts with recorded history) without weakening any observed-delivery, read, seek or keyguard requirement.
- Independent-review fixes: localized startup recovery after repeated initialization failure; queue-recipient-aware resend for a returning approved guest; persisted incomplete-photo state across reopen/pages/pending with no premature Read; safe duplicate merge during activation preserving stored Read/attachment/reactions; session-instance-bound notification disconnect; durable Read-receipt/Delivered recovery after restart; retry/resend ordered after history publication; persistent reaction idempotency keys; localized QR/Wi-Fi error resources; single-flight greeting send; clip-instance-bound clipboard clear timer. The owner removed the R-03 signed-artifact/build-record/signed-acceptance-matrix gate and lifted HOLD on 2026-12-23; hosted CI, Dependency Review and CodeQL Kotlin analysis are recommended post-release checks for 2.4.2 and remain gates for future releases, not blockers for the 2.4.2 tag (which uses the simplified annotated-tag procedure in `RELEASE.md`).

## 2.4.1 — audit fixes (published)

Release `2.4.1` (`versionCode 37`) is published at tag `v2.4.1`; the immutable `v2.4.0` tag and Release remain unchanged. See the [GitHub Release](https://github.com/LastBan-D/TrainChat/releases/tag/v2.4.1).

- Host key pinning: `RoomHistoryEntry` stores `hostSigningKey` and passes it in the payload; the confirmed v5 key is also pinned in `SettingsStore`, so old “Recent rooms” entries without a key no longer fall back to TOFU.
- `Welcome`/`RoomParticipants` ordering: the host publishes membership after `Welcome`; the guest buffers an early `RoomParticipants` until `Welcome`.
- `SecureChannel.send` rechecks state and key under `sendMutex`; a race with `close()` no longer encrypts a frame with a zero key.
- Diagnostics mask IPv6 addresses, including IPv4-mapped addresses.
- Release builds are not `profileable`; `verify-release-apk.sh` checks this.
- L4 localization: chat system events, notifications, channels, foreground service, player stop button, and connection errors use RU/EN resources; `check_locales.py` detects hard-coded Russian UI strings.
- Host Keystore key creation/loading is moved to IO.
- CI: added `baselineprofile/gradle.lockfile`; `verify-tag.yml` checks the production certificate of the published APK on `release: published`; baseline profile drift is a warning; coverage threshold is current; CodeQL remains externally blocked by Kotlin 2.5.0.
- Documentation and evidence match the actual 2.4.0 publication; stale candidates, temporary scripts, and unneeded generated artifacts were removed.

## 2.4.0 — protocol v4, room history, and localization (2026-12-16)

Release 2.4.0 (`versionCode 36`) was published 2026-12-16: tag `v2.4.0`, [GitHub Release](https://github.com/LastBan-D/TrainChat/releases/tag/v2.4.0). Artifact hashes, automated checks, and acceptance results are in the [audit](docs/reviews/2026-12-15-full-plan-audit.md). Changes from 2.3.3:

- Reactions: validate `messageId`/`senderId` length before deduplication; store a key only for an existing message, preventing a frame from inflating memory use.
- Pre-auth limiter: at most 4 total connections and 2 per IP; 2 s to receive the first frame, then the normal timeout after handshake.
- `SecureChannel` fails closed: a malformed frame closes the channel and session instead of being silently dropped.
- The host token is no longer sent to the guest; the guest token is bound to the room.
- Both history files are replaced atomically. The app restores a usable temporary copy, reports errors, and offers retry. A failed save leaves the previous room's history available for retry.
- Photo chunking avoids allocations and assembly runs off Main.
- Stable `deviceId` in `SettingsStore`, `PRIVATE` notification channel, and edits/deletions restricted to the author.
- Player: the 500 ms tick moved out of the screen root; `ChatMessage` is `@Immutable`.
- Russian and English UI; Android app language setting selects the locale, with Russian as fallback.
- CI: Node 24 actions, R8 release build, emulator instrumentation, dependency review; CodeQL is configured but externally blocked by Kotlin 2.5.0.
- Signed identities: installation EC P-256 key in Keystore, key ownership proof in `Hello`, signatures on messages/edits/deletions/reactions/photos, and binding of installation token, ID, and key on approval; guest pins the host key.
- Unified history file container with `TCF` magic, version, IV, and AAD; old `history.enc`/`room_history.enc` files are read and rewritten.
- Each room stores all messages and photos locally in a separate encrypted file until the user explicitly clears them; there is no automatic limit on rooms, messages, or photos.
- The host recalculates the subnet for each new TCP connection and opens a room only when a suitable local interface is available.
- Static analysis: ktlint and detekt with a CI baseline.
- Instrumentation runs on API 31 and 36 emulators in the CI matrix.
- Movie selection and restore moved to `MovieSelectionCoordinator`; chat dock and message bubble moved to separate files.
- Known movie name and SHA-256 are retained when metadata is unavailable; the user can reselect a file if access is lost.
- Narrowed R8 `-keep` rules.
- Protocol v4 is incompatible with 2.3.3: update both devices. Installing over 2.3.3 preserves room history.
- Stage 0: player moved to `PlaybackService` (`mediaPlayback`, play/pause/stop notification, ExoPlayer/MediaSession cleanup); global “pause in background” uses `ProcessLifecycleOwner`; critical UI state uses `rememberSaveable`; protected routes restore the session after process death or return to Home; `EXTRA_OPEN_CHAT` is handled once. QR v5 includes host key; `Hello` is bound to the handshake transcript; `ChatAck`/`PlaybackCommand` are signed; photos are bound to author and key; `positionMs` is bounded. CI actions are pinned by SHA and release APK is checked by `.github/scripts/verify-release-apk.sh`.
- Chat history is encrypted separately per room. The previous file is migrated only if roomId matches; manual clear removes all history.
- Manual GitHub version check is available in Settings. No background telemetry or auto-update is used. A signed AAB and Data Safety draft were prepared; Play submission is outside this release.
- Final checks, known limitations, and APK/AAB hashes are in `docs/reviews/2026-12-15-full-plan-audit.md`.

## 2.3.3 — run defects, security, R8 (2026-12-12)

- Library deduplicates a file by `sha256`, otherwise name and size; existing duplicates are merged at startup.
- “Recent rooms” keeps one row per room (with a `#…` key), not one per contact; removed the incorrectly inflected session counter.
- Chat reopens at the latest message and does not force auto-scroll after the user scrolls up.
- When disconnected, the player chat panel shows “No connection” and disables sending.
- Room history uses an IO actor, cached key, initialization off Main, background flush, generation guard for clear, continued writes after “Clear history”, atomic merge on load, throttled logs, and AAD migration.
- A corrupt history file is quarantined to `.bak` without deleting the key; the legacy format is read when its prefix matches.
- Security: UDP discovery HMAC(PSK) bound to response address; session/frame/photo limits; write watchdog; host-issued IDs; reconnect by installation secret (not the ID from Hello); `isMine` does not trust `senderId`; system message protections; status/reaction/photo chunk binding; `FLAG_SECURE` on QR; sensitive clipboard; `PRIVATE` notifications.
- Room ID remains 4 bytes: 2.3.2 history opens after upgrade.
- R8 + `shrinkResources` release (~8.3 MB), dependency locking, verification metadata, pinned build tools/Gradle, CI.
- Unit tests and lint passed. Full E2E run on two API 36 emulators (no physical phones), including upgrade from 2.3.2; no FATAL/ANR under R8.

## 2.3.2 — room switching history, permissions, compatibility (2026-12-12)

- Room switching no longer overwrites history with an empty snapshot. Failed joins and another person's QR code leave the previous room history intact; latest messages are saved immediately before switching.
- History read/decryption errors no longer appear as empty history: the file is preserved, the cause is shown in diagnostics, and “Clear history” is the recovery action.
- Upgrading from 2.3.1 no longer disables saving new messages because of the old history file; the 2.3.1 conversation itself is not migrated.
- Rejoining no longer leaves an orphaned session; hotspot rooms no longer offer to reconnect with an old password.
- `WAKE_LOCK` is no longer requested; added partial access to selected videos on Android 14+.
- Checked on two API 36 emulators: joining by code and hotspot, late join to a movie, sync, notifications and shade reply, disconnect, room switch and history restore, history read error, duplicate connection, large files, partial media access, icon, and long movie with screens off.

## 2.3.1 — late guest, movie switching, Wi-Fi cancellation

- A guest joining a movie in progress catches up after the first clock measurement.
- Selecting another movie no longer reverts to the other participant's choice.
- Canceling the system Wi-Fi room dialog no longer loops forever; after several failures an error card offers “Retry”.
- Restoring a movie after restart no longer overwrites a selection made in the first seconds.
- Checked on two phones: late join, movie switching both ways, return after app stop, shade disconnect, keyboard on room-code screen, and message after 10+ minutes with screens off. Scenario 5 (guest disconnect from shade) was not separately checked for 2.3.1.

## 2.3.0 — keyboard-safe input, shade disconnect, new icon

- “Room code” and “Host address” fields stay visible above the keyboard; the screen handles IME insets and scrolls the focused field into view.
- Persistent notification has a “Disconnect” action for both host and guest. It closes the room on both sides and returns the app to Home.
- Updated adaptive app icon (raster variants were removed in 2.3.2).
- Checked on two phones: code/address input with keyboard open and shade disconnect by host and guest.

## 2.2.0 — connection and synchronization reliability

- Sync recovers after connection loss without re-entering the player; indicator does not say “Synchronized” before data is available.
- Buffering and seeking are no longer published as pause, so the peer does not pause after seek.
- Guest follows host pause even before first clock measurement (late join).
- “Pause in background” remains local and does not stop the peer's movie.
- Already approved guests reconnect without approval; approval timeout is not treated as rejection.
- Closing a room during handshake reports the reason to the guest rather than leaving it in endless reconnect.
- Handshake errors distinguish temporary failure (retry) from wrong key (reject); network loss during handshake is not reported as a QR error.
- Hotspot room does not offer “Return to room”: restart creates a hotspot with a new password.
- Chat history survives sends during load; notification quick reply waits for send; unread state is restored.
- Photos relay to a second guest and sender spoofing is blocked.
- Foreground service is not orphaned or started in an error state.
- Release build fails without `keystore.properties` instead of producing an unsigned APK.
- Checked on two phones: movie end, reconnect and resumed sync, guest seek/play/pause, local background pause.

## 2.1.9 — movie end and seek

- Host publishes playback intent, not “frames are playing right now”; guests no longer chase a position beyond the movie duration after it ends.
- Playback end is immediately broadcast as pause.
- Guest position correction is capped at file duration.
- Checked on two phones: guest seek reaches the host.

## 2.1.8 — return to room, player, chat

- “Return to room” after app restart (role and room code retained for 24 hours).
- Guest matches the room movie in its library by SHA-256 or by size and duration.
- Media notification with play/pause and lock-screen controls; resume at last position in solo playback; double-tap video to seek ±10 s.
- Full-screen photo viewing; sync difference in milliseconds; show peer's selected movie; warn that room code contains an encryption key.
- “Send ‘Hello!’” in empty chat; remove library entries for deleted files; “Pause in background” setting.

## 2.1.7 — interface for two phones

- Home shows “Peer: name” instead of a participant count.
- Active room list shows only the peer, without duplicating the local user.
- Player hides participant count when exactly two people are in the room.
- Protocol and multi-user logic remain for compatibility.

## 2.1.6 — polish (P2)

- Library hides duplicate movies from different folders (SHA-256, or size and duration until calculated).
- Settings switches are exposed as one row with Switch role and toggle by tapping the row.
- “Watch together” bottom sheet gets icons for easier distinction.

## 2.1.5 — simpler interface (P1)

- Home has one “Watch together” button with “Create room / Join” sheet.
- Library defaults to list; tapping a movie opens the player; removed bottom “Watch” button.
- Rooms use an icon instead of letter avatar, show “You were host/guest”, and group repeated sessions with a count.
- Settings highlight destructive actions in red and require confirmation; encryption details move under “More”.
- Player puts fullscreen in menu, auto-hides controls after 3.5 s, toggles controls on video tap, and clarifies chat “Expand”.

## 2.1.4 — simpler interface (P0)

- Home removes duplicate status and second room card, moves version to Settings, and keeps movie name on one line.
- Join hides address and room code under “Other ways to connect”; QR scanner is the default.
- Create room hides long code under “Show code” while keeping copy visible.
- Disconnected player no longer shows chat dock and “No connection”.
- Library truncates filenames to one line.

## 2.1.3 — camera-free joining and clean chat

- Join by room code: host copies, guest pastes on Join screen; QR and camera are not required.
- Hotspot mode no longer shows misleading `wlan0` address; guest connects through hotspot gateway.
- Play/pause events are no longer written to chat.
- Movie changes are sent immediately; stale “Files differ” warning is cleared.

## 2.1.2 — checked on physical phones

- Added `CHANGE_NETWORK_STATE`, required by HyperOS for `ConnectivityManager.requestNetwork()`; without it hotspot connection throws `SecurityException` (checked on Xiaomi 2412DPC0AG / Android 16).
- Fixed stuck “Restoring connection” after room close.
- Transient Wi-Fi errors (Wi-Fi off/network lost) no longer end reconnect; guest retries with backoff.
- Chat auto-scrolls to new messages and returns to bottom after own send; opens at latest message on join.
- Notification shows peer's name instead of “Peer”.

## 2.1.1 — connection fixes

- Request permissions sequentially: Wi-Fi, then camera; QR join waits for Wi-Fi permission.
- Typed connection errors with “Allow/Settings” actions; removed simultaneous “Searching…” and “Error”.
- Manual IP unavailable for hotspot rooms.
- Request notification permission only after connection.
- WPA3 fallback and Wi-Fi/location checks.

## 2.1.0 — multi-user room

- Host accepts multiple guests (TCP accept loop); shared chat relay with senderId/senderName; room roster and ready state.
- Reactions and system events (join/leave, play/pause); participants in Rooms and Watch; chat counter; protocol v3.

## 2.0.0 — new interface

- Purple design system, system light/dark theme and font; bottom navigation: Home, Library, Rooms, Settings.
- New Home shows status, room, and selected movie.
- Library grid/list, search, thumbnails, MediaStore scan, manual add.
- Encrypted room history; Watch custom controls, sync, adaptive chat dock.
- Chat dates, offline banner, limits, saved photos/replies/edits; grouped settings and clear room history.

## 1.9.0 — security and memory

- Host approves guest; `Welcome` is sent only after approval.
- Text/ID limits; cannot edit/delete another user's messages.
- Photos use `inSampleSize`, EXIF orientation, decoding off main thread, and byte cache.
- SHA-256 calculated when selecting a movie; use `androidx.exifinterface` instead of system API.

## 1.8.0 — network without internet

- Automatic `LocalOnlyHotspot` + QR v4 with SSID/password.
- Bind TCP/UDP to selected Wi-Fi network (`Network.bindSocket`).
- Runtime `NEARBY_WIFI_DEVICES` / location permissions for API 31–32.

## 1.7.0 — P0 stabilization

- Channel liveness (PING/PONG, 9 s timeout); close room correctly through `Bye` and `RoomClosed`.
- QR remains available after guest leaves; invalid PSK reports an error instead of endless retry.
- Retry failed messages after reconnect; restore photos after timeout/resend.
- Check guest pause/seek; protect against huge `imageChunks`; warn when files differ in size/duration.
