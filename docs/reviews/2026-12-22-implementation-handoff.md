# TrainChat 2.4.2 implementation and acceptance handoff (2026-12-22)

> **Historical document (superseded 2026-12-23).** The HOLD verdict and remaining-gate lists below describe the state at the time of this handoff. The owner decision of 2026-12-23 removed R-03 (signed production artifact, build record and signed acceptance matrix) from 2.4.2 scope, lifted HOLD and set release status to READY; hosted CI and CodeQL Kotlin analysis are recommended post-release checks for 2.4.2 and remain gates for future releases. The 2.4.2 tag uses the simplified R-03-excluded procedure in [RELEASE.md](../../RELEASE.md#242-only-tag-procedure-r-03-excluded-owner-decision-2026-12-23). See [PLAN.md](../../PLAN.md#owner-decision-2026-12-23-r-03-removed-hold-lifted).

**Candidate verdict: HOLD (historical).** Latest published release remains 2.4.1 (`versionCode 37`). Candidate 2.4.2 (`versionCode 38`) was worked through stages 0–5 as far as the local environment allowed; nothing was committed to the project branch, tagged or published.

## Stage status

| Stage | Status | Notes |
|---|---|---|
| 0. Baseline and disposable emulator preflight | Complete (dirty-tree baseline) | Baseline run in `dist/acceptance/2026-12-22-stage0-dirty/`: 569 JVM tests/81 suites, 34.68% line coverage, 47 Python tests, locale check, lint 0 errors/58 warnings/5 hints, ktlint/detekt passed, debug APKs built. Created `tc-accept-31` (API 31) and `tc-accept-36` (API 36) Pixel 6 AVDs, verified shared AndroidWifi ping 2/2 both ways. Integration target `origin/release/2.4.1` inspected; missing published `docs/releases/2.4.1.md` restored and target notification/screenshots preserved. |
| 1. Chat state, storage and measurement | Complete locally | P1 room-switch livelock replaced by suspending state transition with serialized mutation/switch and snapshot-loop retry; R8-10 pending read boundary, legacy boolean overlay handling, page revision checks, monotonic delivery state; R8-06 storage diagnostics measured, targeted cleanup separated from commits, bounded two-room index cache. Tests added in `PagedChatRepositoryTest`. |
| 2. Media, controls, reconnect | Complete locally / device-paired scenarios not fully re-run | App-lifetime player event controller bound to active player; verified content generation bound to prepared item and match/remote gating; SAF grant ownership follows library entries with lost-access rows and new-grant path, failed picker change restores prior selection; guest reconnect counter resets only after usable session established. Focused JVM tests added; signed paired scenarios remain open. |
| 3. Acceptance evidence strengthening | Complete locally | Report schema 3, upgrade phases/per-role identities/data items, timed distributed soak exchanges and per-role PSS/PID cadence validation with explicit policy tolerances, crash/ANR coverage, restart photo timings; negative fixtures/tests; isolated build record end-to-end test in clean checkout. |
| 4. Integrated verification | Partial | Fresh dirty-tree verification passed JVM/Python/locale/static/debug instrumentation/L-01 storage+migration/notification fixture/Home smoke; clean snapshot `c3aeb3d98e467865e2da36a70828d950c73e029b` built with production certificate and APK verified (`178ce4b9…`). Hosted CI/CodeQL unavailable; full signed 12-row matrix and 30-minute signed soak not executed. |
| 5. Release decision | HOLD recorded | `release_manifest.py create` on clean snapshot exited 1 because acceptance matrix is absent; no manifest, tag or publication created. |

## Files changed / added (working tree)

- Chat state/storage: `chat/HistoryPersistence.kt`, `chat/ChatRepository.kt`, `chat/MessageStore.kt`, `data/MessageStore.kt`, `data/BoundedRoomStore.kt` (plus diagnostics counters/cache), `PagedChatRepositoryTest.kt`.
- Media/player/connect/library: `ui/player/PlaybackSyncBridge.kt`, new `ui/player/PlaybackSyncController.kt`, `media/PlaybackController.kt`, `media/MovieLibrary.kt`, `media/MediaLibraryStore.kt`, `media/MediaStoreScanner.kt`, `di/MovieSelectionCoordinator.kt`, `di/SyncCoordinator.kt`, `di/AppGraph.kt`, `ui/screens/PlayerScreen.kt`, `ui/screens/LibraryScreen.kt`, `ui/state/ScreenStateHolders.kt`, `connect/GuestConnector.kt`, `connect/ConnectionManager.kt`, `transport/BackoffPolicy.kt`; tests `MovieSelectionCoordinatorTest.kt`, `PlaybackControllerTest.kt`, new `GuestConnectorTest.kt`.
- Android diagnostics: new `app/src/androidTest/.../data/HistoryDiagnosticsMeasurementTest.kt`.
- Acceptance tooling: `tools/release_report.py`, `tools/release_matrix.py`, `tools/release_acceptance.py`, `tools/acceptance_policy.json`, `tools/check_l01_instrumentation.py`, tests `test_release_matrix.py`, `test_release_manifest.py`.
- Documentation: `docs/releases/2.4.2.md`, `README.md`, `CHANGELOG.md`, new `docs/privacy/data-safety-2.4.2.md`, restored `docs/releases/2.4.1.md`.
- Evidence: `dist/acceptance/2026-12-22-stage0-dirty/`, `dist/acceptance/2026-12-22-stage4-dirty/`, `dist/acceptance/2026-12-22-clean-snapshot/`.

## Verification results on current working tree (dirty development evidence)

- JVM/Robolectric: **581 tests in 82 suites**, 0 failed/errors/skipped; JaCoCo line coverage **34.77%** (gate 27%).
- Python: **49 tests passed**; `check_locales.py` passed (RU/EN parity, placeholders, no hardcoded UI strings).
- Static/debug build: lint **0 errors / 58 warnings / 5 hints** (baseline unchanged), ktlint/detekt passed, debug app + test APKs built (`app-debug-current.apk` SHA-256 `839948ca…`, test `ff49338a…`).
- Disposable AVDs: API 31 (`emulator-5554`) and API 36 (`emulator-5556`), shared AndroidWifi `10.0.2.16`/`10.0.2.17`, ping 2/2 both directions.
- Debug instrumentation full suite: `OK (28 tests)` and shell exit 0 on both APIs; phase-specific notification test skipped by assumption in general run and verified separately.
- Notification stale-reply fixture: `OK (1 test)` capture + force-stop + verify on both APIs; distinct PIDs and all assertion fields true (API 31: 8542→8594; API 36: 6000→6043).
- Home process-death smoke: passed on both APIs.
- L-01 debug storage/migration: `check_l01_instrumentation.py` passed policy on both APIs. 1,000/2,500/5,000 workloads write 2.61–13.13 s, open 58–106 ms, read 1.45–6.70 s, 9.89–49.52 MiB files; 5,000-message 2.3.3 and 2.4.1 migrations 19.00–21.12 s with 107.3–114.4 MiB PSS delta, source removed, messages and photos verified.
- R8-06 diagnostics: warm append/update ~42–52 ms with 0 index shard reads, 1 shard + 1 chunk written, 0 full-directory cleanup scans; cold first mutation 98–331 ms reads 8/40 index shards; A→B→A latest-page opens 32–50 ms read 1–2 shards, 2 chunks, 5 attachments; retained 1,000-message window 164,450 chars releases to 0 on room switch. Full JSON in run directory.

## Clean snapshot build and gate check

- Clean local snapshot commit: `c3aeb3d98e467865e2da36a70828d950c73e029b` (separate temp copy, **diagnostic only**, not the project branch commit; source code matches this working tree, with only these post-build documentation hash updates differing).
- Isolated production-signed build (`release_build_record.py build`) succeeded: APK `178ce4b9392e2448cea7739d30a48b8d639c7f624c279441be939a1a882d3d22` (6,976,531 bytes), AAB `d4e91889…`, mapping `d3b6d11e…`, debug app `4a78a5c4…`, debug tests `e8db7e02…`.
- `verify-release-apk.sh` passed (version 38/2.4.2, minSdk 31, CN=TrainChat, certificate `57924ea7…`, 16 Android permissions + app permission).
- `release_manifest.py create` exited **1** (missing `dist/2.4.2-matrix.json`); no tag/manifest created.

## What keeps the candidate on HOLD

1. Clean integrated commit on the project branch (`release/2.4.1` remains dirty; snapshot is separate and unmerged; temporary integration snapshot SHA is not an accepted commit).
2. Full 12-row signed acceptance matrix (U-01–U-03, C-01–C-04, P-01/P-02, M-01, N-01, L-01) on the final signed APK from fresh AVDs; includes per-phase upgrade identity/data evidence and 30-minute signed soak. Not run in this pass.
3. `ffmpeg`/`ffprobe` absent from PATH/SDK/user profile, blocking the prescribed synthetic video/PNG fixture generation (and therefore video/photo signed scenarios P-01/P-02/C-04/M-01); no substitute fixtures were used for signed evidence.
4. Hosted `build`, instrumentation on API 31/36, dependency-review and CodeQL with successful Kotlin extraction for the final `master` SHA are not available in this local environment.
5. Loaded chat page text/photos still accumulate until room switch (documented tradeoff; decoded bitmaps bounded at 4 MiB), and cold first single-record writes still read all index shards (~100–330 ms).
6. Physical devices/OEM power behavior, real Wi-Fi/hotspots, camera hardware and hands-on TalkBack remain unverified beyond emulator coverage.

## Next executable step

On a final clean integrated commit with signing secrets outside the tree: restore/start fresh API 31/36 AVD pairs, install FFmpeg, generate the synthetic fixtures per `PLAN.md`, run `release_acceptance.py` (host-first, guest-first, legacy) and `release_matrix.py` (including 30-minute soak), upload/obtain hosted CI+CodeQL results for that SHA, then run `release_manifest.py create`; expected remaining exit-1 until all rows, storage/workloads, soak and hosted checks pass.
