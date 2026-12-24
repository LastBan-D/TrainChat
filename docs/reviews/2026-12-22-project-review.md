# TrainChat 2.4.2 project and code review

> **Historical document (superseded 2026-12-23).** The HOLD statements below describe the state at the time of this review. The owner decision of 2026-12-23 removed R-03 (signed production artifact, build record and signed acceptance matrix) from 2.4.2 scope, lifted HOLD and set release status to READY; hosted CI and CodeQL Kotlin analysis are recommended post-release checks for 2.4.2 and remain gates for future releases. See [PLAN.md](../../PLAN.md#owner-decision-2026-12-23-r-03-removed-hold-lifted) and [RELEASE.md](../../RELEASE.md#242-only-tag-procedure-r-03-excluded-owner-decision-2026-12-23).

Review of the Kotlin project on `release/2.4.1` at `248811d`, including the staged, unstaged and untracked 2.4.2 candidate. The cached `origin/release/2.4.1` pointed to `79a2862`, four commits ahead at the time of review. The published baseline is 2.4.1 (37) as recorded in the repository. Candidate 2.4.2 (38) remains **HOLD**.

The review followed Compose/navigation, app graph and service entry points through chat delivery/storage, room pairing and reconnect, library grants and playback, notification actions, and the Gradle/CI/release path. It reconciled product, setup, contribution and release documentation with the current source, previous plan, candidate notes and archived checks. The findings below are from code inspection unless a test run is cited. The existing suites exercise local behavior and interoperability. Physical hardware and hosted checks are outside this run.

## Findings

### P1. Switching rooms can occupy Main while a pending chat write needs it

The paged branch of `saveBeforeSwitch` loops when `clearMessagesIf` returns false. That callback uses `stateMutex.tryLock()`. Chat mutations can hold the state mutex across persistence on the storage dispatcher, with their continuation returning to the main dispatcher. A room switch on Main with a nonempty window can repeatedly fail the try-lock without suspending, preventing the mutation from resuming. Use a suspending state transition with one lock order and assert Main progress during a gated write. [History loop](../../app/src/main/java/dev/trainchat/chat/HistoryPersistence.kt#L399) · [State lock](../../app/src/main/java/dev/trainchat/chat/ChatRepository.kt#L236) · [Chat commit](../../app/src/main/java/dev/trainchat/chat/ChatRepository.kt#L550) · [App scope](../../app/src/main/java/dev/trainchat/di/AppGraph.kt#L110)

### P2. Chat recovery, older pages and live delivery can disagree

- A pending mark-all-read flag survives later appends. Retry merges or writes the entire pending set and then applies mark-all-read, so an incoming message received after the user's read action can lose its unread state. Preserve the operation boundary and verify the badge and persisted status across retry and restart. [Pending state](../../app/src/main/java/dev/trainchat/chat/HistoryPersistence.kt#L193) · [Merge](../../app/src/main/java/dev/trainchat/chat/HistoryPersistence.kt#L236) · [Flush order](../../app/src/main/java/dev/trainchat/chat/HistoryPersistence.kt#L710)
- An older page is published separately from the storage read and is checked against room generation only. A delete or reaction in the same generation can leave the visible window and stored row out of sync. Verify append, delete and reaction against a manually delayed page result, including insertion order and scroll position. [Page publication](../../app/src/main/java/dev/trainchat/chat/ChatRepository.kt#L435) · [Storage read](../../app/src/main/java/dev/trainchat/chat/HistoryPersistence.kt#L586)
- Local send completion can unconditionally write `Sent` after a receipt has already advanced the row. Protect delivered and read states from backwards transitions for both live sends and retries, and check persistence. [Send completion](../../app/src/main/java/dev/trainchat/chat/ChatRepository.kt#L575) · [Retry completion](../../app/src/main/java/dev/trainchat/chat/ChatRepository.kt#L1054) · [Receipt handler](../../app/src/main/java/dev/trainchat/chat/ChatInbox.kt#L220)

### P2. A large history still increases steady-state work

Current latest-page reads can load selected index shards, and the full index cache retains one room. Cold writes can still materialize the full index. Hot writes build full collections and inspect referenced directories. Loaded page records also accumulate while the user scrolls. The batched measurement does not isolate single writes after room open. Measure cold and warm append/edit and retained data with 1,000 versus 5,000 messages before deciding how much storage or window work is needed. [Latest read](../../app/src/main/java/dev/trainchat/data/BoundedRoomStore.kt#L660) · [Cold manifest](../../app/src/main/java/dev/trainchat/data/BoundedRoomStore.kt#L777) · [Directory cleanup](../../app/src/main/java/dev/trainchat/data/BoundedRoomStore.kt#L1007) · [Measurement](../../app/src/androidTest/java/dev/trainchat/data/LargeHistoryMeasurementTest.kt#L249)

### P2. Player rendering, controls and document access have different lifetimes

- Guest commands from system media controls reach the sync engine only while `PlaybackSyncBridge` is composed. A guest who opened Chat or Library can change the local player through SystemUI while the host stays unchanged and can overwrite the guest on the next anchor. Attach outbound sync events to the app/session-owned player, preserving remote-command and local background-pause guards. [Compose caller](../../app/src/main/java/dev/trainchat/ui/screens/PlayerScreen.kt#L169) · [Guest listener](../../app/src/main/java/dev/trainchat/ui/player/PlaybackSyncBridge.kt#L63) · [App sync loop](../../app/src/main/java/dev/trainchat/di/SyncCoordinator.kt#L216)
- The current selection refresh can update the fingerprint and reset its sync anchor at the same URI. `PlayerScreen` prepares by URI and player identity, so the existing source can still point at the previous contents. A tested content generation must bind the prepared item and the match decision. [Sync refresh](../../app/src/main/java/dev/trainchat/di/SyncCoordinator.kt#L70) · [Preparation](../../app/src/main/java/dev/trainchat/ui/screens/PlayerScreen.kt#L182)
- Selecting another document releases the previous SAF grant while the library can retain its row. With a SAF-only provider, reopening a former selection after restart can fail. Exercise two retained documents and make grants follow library ownership. [Picker selection](../../app/src/main/java/dev/trainchat/di/MovieSelectionCoordinator.kt#L147) · [Grant release](../../app/src/main/java/dev/trainchat/di/MovieSelectionCoordinator.kt#L240)

### P2. Paired release reports omit observations needed for their verdict

- The upgrade runner records individual devices, but aggregation retains a reduced form and validates the aggregate data list. Mixed-version delivery checks run without independently verifiable per-phase installed identities and on-device results in the final report. Preserve and validate outcomes per phase and device. [Upgraded data](../../tools/release_acceptance.py#L363) · [Mixed exchange](../../tools/release_acceptance.py#L424) · [Aggregation](../../tools/release_matrix.py#L165) · [Validator](../../tools/release_report.py#L427)
- The soak validator checks total duration and distinct marker strings but not elapsed-time coverage of the exchanges and per-device samples. Require timestamps spread across the interval and sample/cadence coverage for each role. The current full matrix starts the soak after the storage check, so a failed storage component blocks the soak in that run. Use explicit incomplete statuses if adding component-only runs. [Soak validation](../../tools/release_report.py#L296) · [Execution order](../../tools/release_matrix.py#L1217)

### P3. Reconnect backoff resets before a usable session exists

The guest resets its reconnect failure counter when the transport opens, before the application session succeeds. Repeated recoverable failure between these states can keep automatic rediscovery below its threshold. Test with an injectable connector and reset on established session instead. [Guest loop](../../app/src/main/java/dev/trainchat/connect/GuestConnector.kt#L121)

## Changes already present in the candidate

The current code contains the isolated release builder, real stale-reply `PendingIntent` fixture with a separate process phase, media revision checks on restore, localized fallback names, page-generation reset on room switch, selective latest-page shard loading and a first-frame requirement in the player acceptance runner. These implementations supersede the corresponding earlier review proposals. Stage 4 requires fresh evidence for the integrated build. [Prior findings and fixes](2026-12-21-project-review.md#исправления-по-итогам-ревью)

## Verification on this working tree

| Check | Observed result |
| --- | --- |
| JVM/Robolectric | Fresh Gradle execution, 569 tests in 81 XML suites, 0 failures, errors or skips. JaCoCo 34.68% vs. a 27% gate. |
| Python and resources | 47 test cases passed. RU/EN key, placeholder and hardcoded UI-string checks passed. |
| Static checks and debug artifacts | Gradle passed lint, ktlint, detekt and both APK assembly tasks with Gradle incremental outputs permitted. Lint reported 0 errors, 58 warnings and 5 hints. |
| Standalone debug emulators | Each runner reported `OK (26 tests)` with one phase-specific assumption skip. The separate notification capture/force-stop/verify sequence passed on both APIs and recorded different PIDs. Home process-death smoke also passed on both APIs. |
| Storage and migration | The raw L-01 payloads from both full suites passed the shared policy. This includes all six size/API workloads and both legacy formats on each API. |
| Paired AVD preflight | Emulator 37.3.10.0, Google APIs/x86_64 on API 31 and 36. Both `wlan0` peers replied to 2/2 pings in each direction on AndroidWifi. This verifies AVD connectivity. |

The tested debug app SHA-256 was `06c7291519efb71d86c81af8bca35cda12c79fe37f8dc6ab1d3b5cf35f96a893` and the debug test APK SHA-256 was `dbec19e85d163b1e033e19c282281641af0856acf1d39697c5efb6fd29bc256b`. The worktree was dirty. The local run generated no final production build record, signed matrix, signed 30-minute soak or hosted CI/CodeQL result for a final SHA.

Run logs are in `dist/project-review-avds/` and `dist/project-review-gradle.log`. The Android totals are runner totals for this build. The phase-specific notification result comes from the explicit second invocation, and the storage verdict comes from the measured payloads as well as successful instrumentation.

## Repository changes from this review

The two active plans were consolidated into [PLAN.md](../../PLAN.md), and references now point to that file. Local copies of both preceding drafts are in `dist/project-review-original-plans/`. The release skill now directs the agent to the isolated `build` command recognized by the manifest. Archived review/evidence files remain available. Application code and Git index were left as found.
