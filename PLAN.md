# TrainChat — Development and Release Plan

- **Latest published release: 2.4.1 (`versionCode 37`).** Tag `v2.4.1` points to `6aa610a4059c8bb5866b94ab2dd2dd6e214d2953`. Published APK SHA-256: `4fb6ca9c5260cf90efef0e60be66915568533babaae506ad2e6c74b9c2477008`. The signed AAB and R8 mapping are in the local `dist/TrainChat-2.4.1-release-archive.zip`. [GitHub Release](https://github.com/LastBan-D/TrainChat/releases/tag/v2.4.1)
- **Local candidate: 2.4.2 (`versionCode 38`), status HOLD.** Artifact provenance verification is implemented and checked locally (R8-02). Release still requires production acceptance against the full R8-01 matrix and final SHA verification in hosted CI. Publication is deferred by the owner's decision. [Release readiness review, 2026-12-20](docs/reviews/2026-12-20-release-readiness.md)
- **Acceptance is automated.** The owner's decision of 2026-12-16 remains in effect. Record automated results and coverage boundaries for every matrix row. Google Play publication requires a separate decision.

## Where to start

- [2.4.2 release gate](#13-release-gate-for-the-next-kotlin-patch) tracks the signed APK acceptance matrix and final CI checks.
- [Documentation and GitHub follow-up](#17-documentation-and-github-follow-up) tracks the English documentation rollout and public repository presentation.
- [2.4.0 baseline](#1-baseline) starts the historical plan and acceptance record. See also the [2.4.0 release notes](docs/releases/2.4.0.md).

---

## 1. Baseline

| Item | Fact |
|---|---|
| HEAD | `f9e032d…`, branch `plan/2.4-acceptance`, local `origin/master` |
| Version | 2.4.0 / 36; minSdk 31, targetSdk 36, compileSdk 37 |
| Release APK | v3 signature; certificate matches 2.3.3; checked by `.github/scripts/verify-release-apk.sh` |
| Unit tests | 449/449, 0 failures/errors/skipped |
| Instrumented | 8/8 on API 31 and 8/8 on API 36 (debug) |
| Python | 7/7 |
| Lint | 0 errors; ktlint/detekt passed |
| Release smoke | installed/launched on API 36, cold start ~1.5 s, no crash |
| Stage 0 | **closed** 2026-12-14 (R0-01…R0-07, report `docs/reviews/2026-12-14-stage0-completion.md`) |
| 2.4.0 acceptance | **stage 3 closed** on signed APK SHA-256 `44b0369fe393050e747f8f0bc7bec313eaaa5a638e485ae6f28aabdf592ac67`; audit: `docs/reviews/2026-12-15-stage3-audit.md` |
| Publication | tag `v2.4.0` created 2026-12-16 at `e0f7b67`; GitHub Release published; not submitted to Play |

**Decision:** the historical status when the original plan was written was that stage 3 was closed and stage 6 had not started. Current publication approval is determined by the release gate in section 13 and the latest audit. Hosted CI and automated acceptance of the final APK are required; manual checks were excluded by the owner's decision of 2026-12-16.

---

## 2. Working rules

1. Do not add products or expand user scenarios in stages 0–2.
2. One APK, one acceptance run. Any code/manifest change after acceptance requires a new build and rerunning the affected matrix rows.
3. Every task has an acceptance criterion and a verification method.
4. A file/class/screen alone does not prove a task is complete: an automated test, AVD smoke check, or verifiable artifact is required. Manual checks are not required for the 2.4.0 release gate (owner's decision of 2026-12-16).
5. Do not put secrets, passwords, or keys in git, logs, reports, or screenshots.
6. Mark new product requirements `[PRED]`; they are not approved until a separate decision is made.

---

## 3. Stage 0. Critical blockers — closed

**Goal:** remove risks that could cause a release to lose data, a key, or the primary user flow.

**Status:** all stage 0 tasks closed in commit `f9e032d5d9fb11f89e6fd620ee3b28b9fd94f743` (code, unit tests, CI/release script, report `docs/reviews/2026-12-14-stage0-completion.md`).

| ID | Task | P | Dependencies | Estimate | Completion criterion | Status |
|---|---|---|---|---|---|---|
| R0-01 | Protect release key and passwords | P0 | — | 0.5–1 d | JKS and `keystore.properties` outside repo; restricted ACL; `git grep` returns no matches | Closed |
| R0-02 | Restore and commit the full acceptance matrix | P0 | — | 0.5 d | U-01…U-03, C-01…C-04, P-01/P-02, M-01, N-01, rotation, reactions/edits, and L-01 in plan; matrix committed | Closed |
| R0-03 | Media FGS and player notification | P1 | — | 2–4 d | Audio/notification work in background; play/pause/stop from lock screen; player is released | Closed |
| R0-04 | Global “pause in background” | P1 | R0-03 | 0.5–1 d | Setting works on Home/Player/Chat/Settings; return behaves correctly | Closed |
| R0-05 | Process death and session restoration | P1 | R0-03/04 | 5–10 d | Kill on Player/Chat/Join does not leave a dead screen; critical UI is restored; notification does not open empty chat | Closed |
| R0-06 | Integrity of chat and control messages | P1 (gate) | R0-02 | 2–4 d | Another author's photo is not attached; ack/ready/media/playback are attributed; replayed Hello is rejected; host key pinning is resolved | Closed |
| R0-07 | CI and release artifact verification | P2 | — | 2–3 d | Python + release verification + pinned actions + JDK 21; verifiable release script | Closed |

### R0-01. Signing key

- Move `trainchat-release.jks` and `keystore.properties` from the project root to a protected directory/secret manager.
- Restrict ACLs on the directory and files.
- Do not commit the signing key or passwords; `git grep` must return no matches.
- Do not rotate the key without a need: rotation breaks updates to already installed APKs.
- Check that IDE caches, archives, and cloud copies contain no secrets.

### R0-02. Acceptance matrix

Required rows:

- **U-01:** upgrade 2.3.3 → 2.4.0 on API 31/36; messages, photos, reactions, settings, recent rooms; no duplicates.
- **U-02:** mixed 2.3.3/2.4.0 pairs; controlled error; two 2.4.0 devices exchange messages.
- **U-03:** clean install → create/join → working room.
- **C-01:** QR/code, invalid input, retry.
- **C-02:** Wi-Fi/camera denial, manual path, grant, retry.
- **C-03:** cancel approval, timeout, retry.
- **C-04:** Wi-Fi disconnect/reconnect, chat/player recovery, no duplicates.
- **P-01:** start/pause/seek, rotation, fullscreen.
- **P-02:** “Different files” ↔ shared file.
- **M-01:** text, reply, reaction, edit, delete, photo, return to video.
- **N-01:** notifications, lock screen, quick reply, open chat.
- **L-01:** 20–30+ minute session without ANR, leaks, or lost messages.

For each scenario, record: ID, APK SHA, API/device serials, roles, network, steps, expected/actual behavior, result, and log/screenshot.

### R0-03. Background playback and media notification

- Move `PlayerNotificationManager`/MediaSession from `PlayerScreen` to the app/service layer.
- Use `MediaSessionService` or an FGS with `mediaPlayback`.
- Support controls on the lock screen and in the notification shade.
- Release ExoPlayer/MediaSession through an explicit lifecycle.
- Check audio focus, headphone disconnect, backgrounding, and return.

### R0-04. Pause in background

- Move the lifecycle observer to `ProcessLifecycleOwner`/Activity.
- `ON_STOP` → pause when the setting is enabled; `ON_START` → reset correctly.
- Do not pause when the setting is disabled.

### R0-05. Process death

- Persist the active session: role, payload/room, status, and last room.
- After a kill, restore automatically or show Home with a clear “Return to room” action.
- Use `rememberSaveable`/`SavedStateHandle` for draft, reply, edit, search, chat dock, fullscreen, and Join fields.
- Handle `EXTRA_OPEN_CHAT` once.
- Test process kill on Player/Chat/Join.

### R0-06. Integrity

- **Photos:** for an existing message, reject a different `senderId`/key; pending image stores its author; add a test.
- **Ack/ready/media/playback:** sign or strictly constrain; accept read receipts only from the recipient; limit `positionMs`.
- **Hello/replay:** bind proof to the handshake transcript/nonce; include the host key in QR when possible.
- Update the threat model in `SECURITY.md`.

---

## 4. Stage 1. Stabilization — closed 2026-12-15

**Goal:** fix reproducible defects in existing features.

| ID | Task | P | Dependencies | Estimate | Completion criterion | Status |
|---|---|---|---|---|---|---|
| R1-01 | `Sending`, edit/delete/react, limits | P2 | R0-06 | 2–3 d | no stuck Sending; edit/delete errors are visible/retryable; retry cannot target another room | Closed |
| R1-02 | FGS/notifications/approval | P2 | R0-03 | 2–3 d | notification matches status; approval works in background or is explicitly limited; permission UX | Closed |
| R1-03 | Permissions and fallback | P2 | R0-04 | 2–3 d | denial does not create a shared room; Allow/Settings paths exist; partial access handled | Closed |
| R1-04 | Wi-Fi reconnect/network binding | P2 | R0-07 | 3–4 d | recovers after Wi-Fi off/on; no WPA3 retry storm; shared network works with cellular | Closed |
| R1-05 | TCP bind/interface names | P2 | R1-04 | 2–3 d | server listens only on the room network; system interface names supported | Closed |
| R1-06 | Player: ENDED/Back/fullscreen/buffering | P3 | R0-04 | 2–3 d | P-01 passes; fullscreen has no bars; Back is predictable; buffering is visible | Closed |
| R1-07 | Atomic writes/schema/prefs | P2 | R1-01 | 3–4 d | write failure does not lose data; schemaVersion; stable token; clearing rooms also clears lastSession | Closed |
| R1-08 | Peer fields/photos/history limits | P2 | R1-01 | 3–4 d | long/future fields do not break ordering; photos stay within budget; decompression bombs rejected | Closed |
| R1-09 | Privacy and minor Android risks | P3 | R1-03 | 2–3 d | QR errors visible; Join uses FLAG_SECURE; logs masked; URI grants released | Closed |

**Closure audit:** `docs/reviews/2026-12-15-stage1-audit.md`. Automated tests passed; P-01 was checked manually on an API 36 AVD. Wi-Fi/cellular network switching and the full release matrix remain part of 2.4.0 AVD acceptance. Stage 1 changes made the previous signed APK candidate stale; rebuild and repeat acceptance under section 2 before publication.

### R1-01. Chat

- Transition `Sending` → `Failed` on upload failure, cancellation, or room change.
- Edit/delete/react errors expose a result and retry/undo.
- Use one 4096-character limit for send/edit; do not accept locally what the receiver will discard.
- `retry` checks room/generation.

### R1-02. FGS/notifications/approval

- Keep `serviceStarted` synchronized with the actual service.
- Notification text: hosting/connecting/reconnecting/connected.
- Background approval: notification with Approve/Reject or an explicit limitation.
- POST_NOTIFICATIONS: rationale, distinguish first-time/permanent denial, provide Settings path.

### R1-03. Permissions

- Do not automatically start a shared network after Wi-Fi permission denial.
- Join: camera denial card with “Allow”/“Settings”.
- Media: permanent denial → Settings; partial access → request again.
- Remove dead ends from manual room-code entry.

### R1-04/05. Networking

- Do not issue WPA3 requests after cancellation; throttle and back off.
- Bind TCP/UDP to the Wi-Fi `Network`, including on a shared network.
- Liveness: run Pong on IO/Default, 15–20 s timeout.
- Bind TCP to the room address; fail closed; resolve interfaces through `ConnectivityManager`/`NetworkInterface`.

### R1-06. Player

- After ENDED: `seekTo(0)` + play.
- `BackHandler`: fullscreen → chat dock → navigation.
- Fullscreen without outer padding; menu beside the button; top bar overlay.
- Buffering indicator; action on the error card.

### R1-07. Data

- `AtomicFileWriter`: fsync directory, generation, verify move to quarantine.
- JSON `schemaVersion` + migrations; do not destroy unknown versions.
- `SettingsStore`: commit/DataStore, generation lock, stable resume keys, Keystore wrapper for install token.
- “Clear room history” also clears lastSession, or the UI separates these actions.

### R1-08. Peer data/photos

- Limit `replyTo`, `senderId`, `actorName`, and `sentAtMillis`.
- Evict by local sequence, not peer timestamps.
- Budget pending images; validate base64; prevent slot overwrite; verify senderId.
- Incoming images: bounds/pixel limit and format allowlist.
- Store each room's history locally without automatic eviction until the user clears it; size is limited only by available device storage.

### R1-09. Privacy

- Use Join `SecureScreen`; disable autofill/suggestions; sensitive clipboard for messages; clear onStop.
- Mask SSID/IP/names in diagnostics.
- Set `VISIBILITY_PRIVATE` for the playback channel; hide notification text by default or ask the user.
- Handle QR errors/races; release URI grants; handle compression/EXIF errors.

---

## 5. Stage 2. Technical foundation — closed 2026-12-15

**Goal:** lower maintenance costs after stabilization without rewriting the project.

| ID | Task | P | Dependencies | Estimate | Completion criterion | Status |
|---|---|---|---|---|---|---|
| R2-01 | Chat/Player/Join/Settings state holders | P2 | R1-01 | 5–8 d | UI tests without AppGraph; readiness requires a room; no ghost messages | Closed |
| R2-02 | Transport decomposition/concurrency | P2 | R0-06 | 5–8 d | 3-peer stress without races; delivery errors visible; closeAll cancels jobs | Closed |
| R2-03 | Layers/typed errors/ConnectionManager | P3 | R2-01 | 4–6 d | no cycles; typed enum; smaller, covered ConnectionManager | Closed |
| R2-04 | IO ownership for library/signing | P3 | R2-01 | 2–4 d | StrictMode shows no heavy operations on Main; no jank | Closed* |
| R2-05 | Toolchain/CI/coverage/baseline | P2 | R0-07 | 3–4 d | JDK 21, release verification, Python, Kover/baseline | Closed |
| R2-06 | Migrations/golden files | P3 | R1-07 | 2–3 d | old/new formats readable; downgrade does not destroy data | Closed |

### R2-01

- One `ChatStateStore`: messages, unread, typing, dedup, issue, room, readiness.
- One `MovieSelectionStore` replaces three stores.
- `AppGraph` remains the composition root; UI receives dependencies/callbacks.
- `isChatReady` is false when no room exists.

### R2-02

- `RoomRouter`, `SignedMessageVerifier`, `ParticipantRoster`.
- Immutable `Peer`/confinement; per-peer queue/actor.
- `bestEffort` catches and logs `Exception`; track delivery result per peer.
- `closeAll` cancels jobs.

### R2-03/04

- Remove cycles `chat↔data`, `chat↔connect`, `crypto↔proto`, `di↔notify`.
- Add `RoomTransport`/`SessionHistory` interfaces.
- Replace string `closeReason`/`SystemEvent.kind` with enum/sealed types.
- Run `MediaLibraryStore.persist`, `upsertInfo`, and `markPlayed` on IO.
- Keep signing/Keystore work off Main; collect diagnostics with `collectAsState`.

### R2-05/06

- JDK 21 toolchain, pinned actions, release verification, tag workflow.
- Kover/JaCoCo, Baseline Profiles, macrobenchmark.
- `schemaVersion`, migrations, golden files.

**Closure audit:** `docs/reviews/2026-12-15-stage2-audit.md`. All six stage tasks were closed through code and checks. UI/state and transport stress are covered by unit/Robolectric tests; instrumentation passed on API 31 and API 36; Python, lint, ktlint, detekt, JaCoCo reports, and release verification with a temporary CI key passed. The Baseline Profile was generated, and cold-start/frame benchmarks were run on an API 36 AVD.

**Historical stage 2 snapshot (2026-12-15):** emulator frame metrics for API 36 are retained as a regression baseline for this AVD configuration. Strict `StrictMode` checks confirmed that library operations do not read or write disk on Main. At the time, a repeat AVD smoke check, official signing, and full 2.4.0 acceptance were still planned for stage 3; hosted CI had not run. These were later completed in stages 3–6 and the 2.4.0 release.

\* R2-04 is closed at the implementation and StrictMode-check level; AVD frame metrics are used only for comparative regression checks.

---

## 6. Stage 3. MVP completion and acceptance — closed 2026-12-15

**Goal:** demonstrate that the current product scope works from one signed APK on two API 31/36 AVDs.

1. **R3-01. Full matrix** on one signed APK (U/C/P/M/N/L + rotation + reactions/edits).
   Criterion: every row passes; report includes APK/source SHA; no open P0/P1 items.
2. **R3-02. Two emulators:** shared network, hotspot, QR/code, approval, text/photo, reconnect, seek.
   Criterion: primary flow works; record API/model/roles/network.
3. **R3-03. Notifications/background:** POST_NOTIFICATIONS, lock screen, quick reply, media controls.
   Criterion: N-01 passes; background playback retains controls.
4. **R3-04. Process death/clean install:** kill on Player/Chat/Join, return, no empty chat.
   Criterion: no dead screens or stuck Sending.
5. **R3-05. Media/partial access:** Android 14+, revoke, request again, Settings.
   Criterion: the library does not “disappear” without explanation.

**Historical stage 3 result (2026-12-15):** all stage tasks were closed through the manual matrix on one signed APK across two AVDs (API 31/36). U-01 used a shared emulated Wi-Fi network; C-01/C-02, notifications, and reconnect were repeated on the final build. Details and limitations are in the [stage 3 audit](docs/reviews/2026-12-15-stage3-audit.md).

| ID | Status on 2026-12-15 |
|---|---|
| R3-01 | Closed: U/C/P/M/N/L matrix passed; APK/scenario details in audit. |
| R3-02 | Closed on API 31/36 AVDs: shared Wi-Fi, hotspot, manual code, approval, text/photo, reconnect, and seek. |
| R3-03 | Closed: notification permission, lock screen, quick reply, media controls, and incoming notification navigation to Chat. |
| R3-04 | Closed: clean launch and recovery after kill on Chat/Player/Join, with no empty chat or stuck Sending. |
| R3-05 | Closed on API 36 AVD: partial access, revocation, repeated request, and Settings navigation. |

---

## 7. Stage 4. Quality, UX, and accessibility

**Status:** closed 2026-12-15; implementation, unit/Robolectric, and API 31/36 AVD checks are documented in `docs/reviews/2026-12-15-stage4-audit.md`. Accessibility Scanner was not installed and TalkBack was not tested manually; semantics were checked with UI tests and the Android accessibility node tree. The audit records this acceptance limitation.

| ID | Task | P | Estimate | Criterion | Status |
|---|---|---|---|---|---|
| R4-01 | TalkBack/semantics/contrast | P2 | 2–3 d | no critical Accessibility Scanner/TalkBack issues; contrast ≥4.5:1 | Closed; manual-check limitation |
| R4-02 | Destructive actions/search/Back/double taps | P2 | 2–3 d | destructive actions protected; search works; Back explains; no duplicates | Closed |
| R4-03 | Strings/plurals/states/adaptive layout | P3 | 3–5 d | no hard-coded strings; Loading/Empty/Error; 200% font/landscape/tablet | Closed |
| R4-04 | Performance | P3 | 3–5 d | no ANR; memory within budget; baseline/cold start | Closed based on available measurements; see limitations |
| R4-05 | Remaining privacy | P3 | 2–4 d | token/buffer/log/channel protected | Closed |

### R4-01

- Add `contentDescription`/`stateDescription` for “⋮”, “📎”, “→/✓”, “✕”, and statuses.
- Remove `combinedClickable(onClick = {})`; add long-click labels/custom actions.
- Ensure status contrast over video; do not use 11sp for important text.
- Check TalkBack on Chat/Player/Library/Join.

### R4-02

- Confirm/undo message deletion, disconnect from chat, and clearing rooms.
- Search: “no results” + reset.
- Back from Create: explain or close.
- Use `launchSingleTop`/in-flight protection.

### R4-03

- Extract remaining strings and plurals.
- Add Loading/Empty/Error/Offline/Retry states.
- Use `rememberSaveable` for input.
- Check 200% font scale, landscape, tablet, and insets.

### R4-04/05

- Baseline Profiles/macrobenchmark; photo/history memory; cold start; lists.
- Store token/ID securely; Join FLAG_SECURE; clipboard; log masking; playback channel PRIVATE.

---

## 8. Stage 5. Testing

**Status:** closed 2026-12-15. Unit/Robolectric, API 31/36 instrumentation, process-death smoke, coverage gate, and release smoke completed; details, limitations, and artifacts are in `docs/reviews/2026-12-15-stage5-audit.md`.

| ID | Task | P | Estimate | Criterion | Status |
|---|---|---|---|---|---|
| R5-01 | Unit/Robolectric for notify/service/player/photo/process death | P2 | 5–8 d | critical scenarios covered; tests stable | Closed |
| R5-02 | Two-process emulator tests | P2 | 2–4 d | host+guest: text/photo/reconnect/seek; release smoke | Closed through AVD acceptance and protocol integration; see audit limitation |
| R5-03 | Process death/rotation/accessibility/landscape | P2 | 3–5 d | scenarios checked/automated | Closed |
| R5-04 | CI | P2 | 1–2 d | Python/release verification/coverage required | Closed |

Required tests:

- `ChatSyncService`: start/stop/foreground restriction/notification.
- `ChatNotifier`/`ReplyReceiver`/`ChatNotificationCoordinator`.
- `PlaybackController`/`PlaybackNotification`/`PlaybackSyncBridge`.
- `ImageChunkAssembler`/`ImageCompressor`.
- Process death: Sending, recovery, ghost messages.
- `SecureUi`/`QrScanner`/URI grants.

### Stage 5 results

**Historical stage 5 result (2026-12-15):** 493 unit/Robolectric tests passed without errors; 13 instrumented tests passed on API 31 and API 36. Python: 12/12. JaCoCo line coverage was 27.47%, above the required CI threshold of 25%. Debug process-death smoke passed on API 31/36; the release APK signed with a temporary CI key passed verification, installation, and launch on a clean API 36 AVD. CI blocks insufficient coverage and includes Python, release verification, API 31/36 instrumentation, process-death smoke, and release smoke. (Current 2.4.0 counts are above: 505/16/14 and 27.61%; hosted CI passed on PR #6.)

**Historical stage 5 result:** R5-02 was confirmed through the host/guest manual scenario on two AVDs in the stage 3 audit; network text/photo/seek/reconnect are also covered by `VirtualPhonesIntegrationTest`. An automated harness with two separate Android processes was not included in this stage: the experimental debug service hung while sending a playback anchor and was removed. The audit records this limitation. The remote hosted GitHub Actions workflow was not run separately at that time (it later passed on PR #6).

---

## 9. Stage 6. Release preparation

**Status:** **closed 2026-12-16** through autonomous automated acceptance. Release 2.4.0 includes the user-approved R6-02 tasks below; the release gate applies to one final SHA and APK. R6-01/R6-02 closed through documentation and automated checks; R6-03 verified by a clean build from SHA `e0f7b67`, verifier/jarsigner/bundletool; R6-04 closed through automated checks (JVM/Robolectric, API 31/36 instrumentation, process-death/release smoke, upgrade over 2.3.3); R6-05 closed by merge PR #6, tag `v2.4.0`, and GitHub Release; R6-06 closed by the final archive.

### R6-01. Documentation

- README/CHANGELOG/`docs/releases/2.4.0.md`/PLAN/RELEASE agree on status, date, version, and limitations.
- Document API 31/36 AVDs, both locales, per-room history, and protocol incompatibility with 2.3.3.
- Remove outdated claims about API coverage, single-room-only history, and chat reset on backgrounding.

### R6-02. Approved 2.4.0 scope

- Store each room's encrypted message history separately until the user explicitly clears it; lazily migrate existing `history.enc` only when roomId matches.
- Russian and English UI; Android selects the app language, with Russian as fallback.
- Keep diagnostics local without telemetry; check the GitHub version only after the user taps the control.
- Update the Baseline Profile for current user flows.
- Prepare a signed AAB and reviewed Data Safety draft; Play publication is outside this release.
- Do not change existing multi-peer connection limits/behavior; expansion and separate acceptance for 3+ participants are deferred.

### R6-03. Final candidate

- Build APK and AAB from a clean SHA; check package, signature, version, permissions, `debuggable`, `allowBackup`, and absence of secrets.
- Record APK/AAB SHA, certificate fingerprint, R8 mapping, size, and version.

### R6-04. Autonomous automated acceptance (manual checks excluded by owner)

- **Passed:** JVM/Robolectric 505/505, JaCoCo 27.61% (25% gate), Python 14/14, locale parity, lint/ktlint/detekt; instrumentation 16/16 on API 31 and 16/16 on API 36; debug/release process-death smoke on API 31/36; release smoke with upgrade over 2.3.3 on API 31/36; hosted CI on `586e1d0` (build, instrumentation 31/36 with `generateBaselineProfile`, benchmark and release smoke, Dependency Review); `verify-release-apk.sh`, `jarsigner -verify`, `bundletool validate`.
- Existing automated tests (`ChatRepositoryTest`, `MultiRoomHistoryTest`, `ReleasedHistoryMigrationTest`, `PlaybackControllerReleaseTest`, `UiSmokeTest`, `VirtualPhonesIntegrationTest`, `MainActivitySmokeTest`, and others) and AVD runs cover the U/C/P/M/N/L matrix, rotation, reactions/edits, migration/room isolation, history clearing, RU/EN, process death, notifications, and player. Manual items are not required as a release gate.
- Coverage limitations (physical devices/OEMs, QR camera, real Wi-Fi/hotspot/reconnect, TalkBack, and CodeQL due to Kotlin 2.5.0) are recorded in the audit as actual boundaries of automated checks, not release blockers.

### R6-05. Publication

- After CI and automated acceptance, merge to `master`, tag the verified SHA `v2.4.0`, and create a GitHub Release with the accepted APK.
- Download the published APK, check its SHA, install it over 2.3.3, and automatically verify launch/data.
- Before publication, leave no open P0/P1 or incomplete automated gates. After tagging, roll back with a new patch and new versionCode.

### R6-06. Archive

- Archive the APK/AAB, R8 mapping, final report, evidence, and 2.3.3 APK.
- Do not put signing keys or passwords in the repository archive.

---

## 10. Stage 7. Post-MVP

Stage 7 proposals were reviewed. The following were separately approved for 2.4.0 and moved to R6-02: multi-room history, AAB/Data Safety preparation, English localization, local diagnostics/manual version check/Baseline Profile. Play publication requires a separate decision.

Multi-peer expansion to 3+ devices and its separate AVD acceptance are outside 2.4.0. Existing host behavior and the current connection limit remain unchanged; this task is deferred.

---

## 11. Critical path

```
R0-01 key
R0-02 matrix
R0-03/04 background
R0-05 process death
R0-06 security
R0-07 CI
        ↓
R1-01…R1-09 stabilization
        ↓
R3-01 full matrix + R3-02 API 31/36 AVD
        ↓
R4 quality (in parallel)
        ↓
R5 tests + R6-02 approved 2.4.0 features
        ↓
R6 final APK/AAB → matrix → tag → GitHub Release → verification
```

**2.4.0 path:** R0–R5 with their limitations → approved R6-02 scope → clean candidate → full matrix → GitHub Release → published APK verification. Any change after acceptance requires a new candidate and rerunning the affected matrix rows.

## 12. Parallel tracks

- **A. Security/data:** R0-01, R0-06, R1-07, R1-08, R4-05.
- **B. Android/background:** R0-03, R0-04, R0-05, R1-02, R1-04, R1-05, R3-03/04.
- **C. UI/UX:** R1-06, R1-09, R4-01/02/03.
- **D. CI/tests:** R0-07, R2-05, R2-06, R5-01…04.
- **E. Documentation/release:** R0-02, R6-01…06.

---

## 13. Release gate for the next Kotlin patch

Stage 8 covers work after 2.4.1. Priorities and rationale are in the [review report](docs/reviews/2026-12-20-release-readiness.md#priority-notes).

| ID | P | Work | Completion criterion | Status |
|---|---|---|---|---|
| R8-01 | P1 | Automate acceptance of the final signed APK (F01) | Report U/C/P/M/N/L with debug/production separated, including data upgrade, mixed pair with 2.4.1, active session after kill, and scenarios on two AVDs. | Open. On API 31/36 confirmed upgrade 2.4.1→2.4.2 in both roles, text, chat recovery after process death, clean install, and initial candidate connectivity. Full matrix and 2.3.3 migration are incomplete. See report. |
| R8-02 | P1 | Link final SHA and accepted artifact to publication (F02) | Record PR and `master` checks with their SHAs. Before tagging, automated tests confirm verification checks SHA-256, package, SDK, permissions, and certificate and rejects mismatches. | Implementation and local checks complete; hosted CI confirmation on the final SHA remains required before tagging. Manifest and published verification procedure are in [RELEASE.md](RELEASE.md). |
| R8-03 | P2 | Preserve distinct library entries and temporarily unavailable URIs (F03) | Different videos with the same name and size remain separate. A confirmed duplicate is merged into one entry. A temporary provider error preserves the entry and metadata. | Implementation and focused Robolectric tests complete locally; candidate/AVD acceptance remains open. |
| R8-04 | P2 | Bind notification actions to the originating room (F04) | N-01 verifies that a valid quick reply reaches the room that created the notification. After a room or process change, a stale reply is rejected without sending to another room. | Room and process token binding implemented; focused local tests pass. Two-client N-01 acceptance remains open. |
| R8-05 | P2 | Restore Kotlin analysis in CI (F05) | CI has a successful Kotlin static-analysis report on the chosen toolchain, or records an agreed alternative result on the same SHA. | Open |
| R8-06 | P2 | Measure opening and writing large histories (F06) | L-01 records session duration, peak memory, and rereading history with photos. Record storage budget and decision if exceeded. History is preserved during migration. | Open |
| R8-07 | P3 | Complete localization of fallback labels (F07) | EN test checks notification participant label and video name when metadata is missing. RU/EN parity passes. | Closed locally: English Robolectric test and `check_locales.py` passed. |
| R8-08 | P3 | Reconcile release checklist and evidence (F08) | `PLAN.md`, `RELEASE.md`, and release notes identify the actual release, its artifacts, and corresponding checks. Each archive item has a version and SHA. | Plan status updated |

### Local review evidence

- The reviewed working tree on `248811d` included uncommitted media-library changes. All 516 JVM/Robolectric and 18 Python tests passed. The debug build, lint, ktlint, and detekt passed. JaCoCo line coverage was 27.68% against a 27% threshold, and lint reported 51 warnings and zero errors. These results cover the local debug path.
- **R8-03 follow-up.** Fixed refresh ordering so a complete scan removes stale MediaStore entries before adding found videos and applying the 100-entry cap. A regression test fills the library with 100 stale entries and verifies a newly found video appears after one refresh. Focused Robolectric test passed. [Refresh logic](app/src/main/java/dev/trainchat/media/MediaStoreScanner.kt) · [Library cap](app/src/main/java/dev/trainchat/media/MediaLibraryStore.kt) · [Test](app/src/test/java/dev/trainchat/media/MediaLibraryStoreTest.kt)
- **R8-04 follow-up.** Notification actions now carry the originating room and a process token; the receiver and chat repository reject replies from a different room or a previous process. Local tests cover context propagation and stale-room rejection. Two-client N-01 acceptance remains open. [Reply receiver](app/src/main/java/dev/trainchat/notify/ReplyReceiver.kt) · [Notification dispatch](app/src/main/java/dev/trainchat/di/AppGraph.kt)
- **R8-07 follow-up.** Missing peer and video names now use RU/EN string resources. The English Robolectric test checks both fallback values, and `tools/check_locales.py` passes resource parity. [Notification fallback](app/src/main/java/dev/trainchat/notify/ChatNotificationCoordinator.kt) · [Video fallback](app/src/main/java/dev/trainchat/media/MediaStoreScanner.kt) · [Test](app/src/test/java/dev/trainchat/notify/FallbackLocalizationTest.kt)
- **Playback benchmark.** The historical two-emulator runs recorded a p95 playback difference of 19–67 ms across four runs on API 36. The result describes that benchmark setup. [Playback report](docs/reviews/playback-2026-12-14-final/README.md#results)

### Candidate acceptance status

The latest partial production run of 2.4.2 on signed APK SHA-256 `3a7c614ce5e77c4404f4cc11170447915c0311b6cfd6e3c236fc20f001bd719b` confirmed camera denial followed by code entry, successful connection/approval, and message exchange on API 31/36. The started L-01 run was stopped at the owner's request after 241 seconds, before the first control exchange; its measurements do not count for L-01. R8-01 remains a blocker; publication is prohibited until the checklist below is complete.

First document scenarios and the manifest in R8-01/02. Check P2 findings alongside the affected matrix rows. Then build a candidate from a verified `master` commit, run automated acceptance, and verify the published APK. Any open P0/P1 blocks release. Record the decision, rationale, and impact for remaining P2 items in the candidate report.

### Before tagging

- [ ] PR passed `dependency-review` and required checks. Final `master` SHA separately passed `build`, `instrumentation (31)`, and `instrumentation (36)`. Record run links, Kotlin analysis result, test counts, and coverage. Current baseline: 513 JVM/Robolectric, 18 Python, 16 instrumentation per API, and JaCoCo threshold 27%.
- [ ] Signed release APK/AAB are built from the final SHA. Candidate manifest links commit, version, `versionCode`, certificate, filenames, sizes, and SHA-256 for APK/AAB/mapping. APK passes build-parameter checks; AAB passes signature checks and `bundletool validate`. R8 mapping matches the AAB. Keep the signing key outside the repository.
- [ ] For each U-01…U-03, C-01…C-04, P-01/P-02, M-01, N-01, and L-01 row, record binary, SHA-256, API, roles, test, and result. API 31/36 emulators check clean launch and upgrade from the previous published release with pre-created settings, chats, photos, and recent rooms. Keep the 2.3.3 → candidate path as a separate migration check.
- [ ] Two-client scenarios include room creation/join, 2.4.1 compatibility in both roles, approval cancel/timeout, network disconnect/recovery, play/pause/seek, rotation, system notification controls, photos, reactions, edits, and quick reply. Record a 30-minute or longer session for L-01. For process death, check recovery or clean exit from active Chat/Player/Join. Record Home smoke separately.
- [ ] Candidate report states AVD limitations for physical/OEM devices, real Wi-Fi/hotspot, physical QR camera, and TalkBack. For each step unavailable on AVD, record a verified automated equivalent and residual risk. Unit, instrumentation, two-client, and smoke results must identify what was actually checked.
- [ ] Reconcile `README`, `CHANGELOG`, release notes, and `RELEASE.md` with the version. Recheck the Data Safety draft against dependencies and data flows when they change.

### After publication

- [ ] Annotated tag points to the SHA in the manifest and includes the manifest in its message. The `release: published` check compares the APK with the tag hash and production certificate. Run the downloaded APK on API 31/36 after installing over the previous release. Archive final links, results, and manifest with APK/AAB/mapping.
- [ ] If rollback is needed, issue a corrective patch with a new `versionCode`. Keep the published release tag and artifacts intact.

## 14. Definition of Done

The task is done when:

1. Code/documentation is changed and a test or manual scenario is provided.
2. No new lint/detekt/ktlint findings.
3. No P0/P1 issues in the affected area.
4. Docs/matrix are updated when behavior changes.
5. For release changes, APK SHA is recorded and the affected scenario is run.

---

## 15. Historical schedule estimate for 2.4.0

| Stage | Duration |
|---|---|
| 0. Critical blockers | 3–5 days |
| 1. Stabilization | 2–3 weeks |
| 2. Technical foundation | 3–4 weeks (in parallel) |
| 3. MVP completion/acceptance | 1–2 weeks |
| 4. Quality/UX | 2 weeks |
| 5. Testing | 2 weeks |
| 6. Release | 1 week |

**To closed testing:** ~3–5 weeks with one developer and two emulators.
**To public release:** ~8–12 weeks including fixes, AVD smoke, and a Play decision. Estimates are approximate and recalculated after stage 0.

## 16. Do not do now

- Do not rewrite the entire architecture.
- Do not add `[PRED]` features before P0/P1 are closed.
- Do not publish an APK with a reduced matrix.
- Do not put secrets/passwords in reports or logs.
- Do not treat passing unit tests as proof of release readiness.

## 17. Documentation and GitHub follow-up

### Audit snapshot

The review covered 42 Markdown files in the `release/2.4.1` working tree at `248811d`. The plan, README, changelog, contributor and setup guides, release and security instructions, and GitHub templates were in English. The remaining two lines with Cyrillic in Markdown quote app UI strings or source code. Four archived playback `analysis.txt` files and the README home screenshot also contain Russian. Preserve the original recorded evidence and use English screenshots for the public README. [Archived playback evidence](docs/reviews/2026-12-14-evidence/README.md) · [Current home screenshot](docs/screenshots/home.png)

GitHub still uses `master` as the default branch. At the time of the review, the public README, plan, and templates on `master` were still in Russian. The About description was also in Russian. The repository topics fit the project, the website link leads to Latest Releases, and the published 2.4.1 release already has English notes and an attached APK. [Repository page](https://github.com/LastBan-D/TrainChat) · [Public plan](https://github.com/LastBan-D/TrainChat/blob/master/PLAN.md) · [Release 2.4.1](https://github.com/LastBan-D/TrainChat/releases/tag/v2.4.1)

### Fix before merging the English documentation

- [x] **Repair both issue templates.** Restored separate `about` and `title` keys and validated both YAML front matter blocks locally. [Bug report](.github/ISSUE_TEMPLATE/bug_report.md) · [Feature request](.github/ISSUE_TEMPLATE/feature_request.md)
- [ ] Confirm both English templates appear in GitHub's issue chooser on the default branch after the documentation branch is merged.
- [x] **Resolve PR #12 branch conflicts.** Merged `master` into `release/2.4.1` at `a4a552c` and pushed the resolved README, PLAN, CHANGELOG, post-release audit, and 2.4.1 evidence to the PR branch. Published 2.4.1 release facts and evidence from `master` are preserved. [PR #12](https://github.com/LastBan-D/TrainChat/pull/12) · [Release notes on master](https://github.com/LastBan-D/TrainChat/blob/master/docs/releases/2.4.1.md)\n- [ ] **Update PR #12 metadata.** Replace the Russian template body with an English summary and give the PR a descriptive English title. This still needs an authenticated GitHub edit.
- [x] **Copyedit the translated review against its source.** Corrected the permission, candidate manifest, and instrumentation terminology; removed the stray line and clarified which branch had unpublished 2.4.1 documents at review time. [Release readiness review](docs/reviews/2026-12-20-release-readiness.md)

### Update the public repository presentation

- [ ] **Update GitHub About.** The repository copy now reads “Watch local videos in sync and chat offline over Wi-Fi on Android.” The live repository setting is still pending. [Repository page](https://github.com/LastBan-D/TrainChat#about) · [About copy in the repository](docs/github-about.md)
- [x] **Simplify the README.** Replaced the 2.3.3 and 2.4.0 details with a short link to the current release, kept one installation flow, and put the Android 12+ and same-file requirements next to the download link. [README](README.md) · [Changelog](CHANGELOG.md)
- [x] Capture English UI and player/chat screenshots. Added an English home capture and an English API 36 player capture with the Chat panel. The player screenshot shows the disconnected state and is not synchronization acceptance evidence. A connected two-client capture remains desirable for release evidence.
- [ ] **Verify the result on the default branch.** Check the public README, plan, contributing and security pages, issue and PR templates, and release links. Open Latest Releases and confirm that visitors can find the signed APK and the current compatibility notes. [Latest Releases](https://github.com/LastBan-D/TrainChat/releases/latest)
