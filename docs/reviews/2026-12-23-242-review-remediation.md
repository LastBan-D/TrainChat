# TrainChat 2.4.2 review remediation (2026-12-23)

**Status at the start of this pass: HOLD** (lifted by the owner decision in [Final status](#final-status-2026-12-23-r-03-removed-hold-lifted)). This pass starts from branch `integration/2.4.2` at
`66171cfc7b67b2a3cda75d31d67ff7e3cd4e393c` and leaves its changes uncommitted in the
working tree of `C:\Dev\TrainChat-integration`. No commit, push, tag or release was made.
TrainChat 2.4.1 (37) remains the published release and the 2.4.2 candidate is not available
for download.

The original working tree `C:\Dev\TrainChat` was neither read nor modified during this pass.
A later device pass continued from `8f38559` in the same integration checkout; its results and the
guest-reconnect fix are recorded in [Later device pass](#later-device-pass-2026-12-23-on-top-of-8f38559)
below; those changes were to be committed together with this document, and until the owner removed
R-03 and lifted HOLD, the status remained HOLD.

## Findings addressed

The identifiers below follow the remediation brief (M = major, m = minor). Repository
reviews describe the same areas by priority (P1/P2/P3) rather than by these identifiers.

| ID | Area | Status | Change | Evidence |
| --- | --- | --- | --- | --- |
| M-01 / P0-01 | TCP read after the handshake deadline is lifted | Fixed | The retry moved to the individual read operation (`DeadlineLiftedInputStream`), so `FrameReader` keeps a partially read header or payload. `soTimeout` is still enforced until the deadline is lifted; a closed socket or an active timeout still ends the link. | `TcpLinkTest` TCP-01…TCP-12, plus a ten-iteration deterministic start-of-read scenario without sleeps |
| M-02 / P0-02 | Socket ownership on cancellation | Fixed | `withOwnedHandoff` registers each socket before any operation that can fail and closes it when the `withContext` result cannot reach the caller. `TcpClient.connect`, `TcpServer.start` and `TcpServer.accept` use it. | `TcpOwnershipTest` NET-01, NET-02, NET-05, NET-06, NET-08 |
| M-03 / P0-03 | History clear reports false success | Fixed | A failed directory listing is a failure, not an empty directory; recursive deletion and sidecar cleanup report incomplete deletion. The retry path and `HistoryIssue.Clear` mapping are unchanged. | `BoundedRoomStoreTest` DATA-01…DATA-12 and staging tests |
| M-04 / P1-01 | P-01 accepted non-transitions | Fixed | Report schema 5 at that pass (current contract is schema 6). Play must be observed as paused→playing and Pause as playing→paused on both roles. Seek is measured while paused, separately for a host-initiated and a guest-initiated command, with a policy minimum delta. | Negative P01 cases, combine rejection, pre-tag rejection |
| M-05 / P1-02 | N-01 seek could be natural playback | Fixed | Seek is measured while paused with per-initiator before/after positions for both roles and a consistency check between the two rounds. | Negative N01 cases, pre-tag rejection |
| M-06 / P1-03 | Two different L-01 parsers | Fixed | One `parse_l01_instrumentation` in `release_report.py` is used by the standalone checker and `measure_storage`. It enforces one terminal code −1, exactly one two-test summary, no failure markers, one payload of each kind, and the shared storage policy. | `test_l01_instrumentation.py` |
| M-07 / P1-04 | A new frame marker did not prove a new player | Fixed | The frame marker now carries the existing player-instance token and the content generation (`trainchat_video_frame_<token>_<generation>`). The validator requires two distinct tokens per role. | `PlaybackControllerTest`; P-01 marker rejection tests |
| m-01 / P2-01 | Architecture guardrail missed fully qualified references | Fixed | The guardrail parses Kotlin code with comments, KDoc and string literals removed. The room check moved into `ChatRepository`, removing `chat → notify`. | `test_architecture.py` (8 tests) |
| m-02 / P2-02 | IPv6 could be partly masked as MAC | Fixed | IPv6 runs before MAC; MAC has hex/colon boundaries; brackets and zone IDs are part of the masked token. | `DiagnosticsLogTest` DIAG-01…DIAG-14 |
| m-03 / P2-03 | Orphaned staging directories | Fixed | Interrupted staging directories are removed once per store instance. Active migrations in this JVM are protected, committed rooms, the legacy source and unknown directories are preserved, and cleanup never follows a symlink outside the root. | STAGE-01…STAGE-10 |
| m-04 / P2-04 | Flaky TCP test | Fixed | The sleeps were replaced by a scripted stream that signals the exact read start; the scenario repeats ten times. | `TcpLinkTest` |
| m-05 / P2-05 | N-01 privacy check could pass on an absent card | Fixed | The check requires a secure keyguard, a published TrainChat notification, a usable UI tree and an observable card before checking the private marker. An unprovable configuration is `incomplete`, not passed. | `keyguard_privacy_verdict` tests |
| m-06 / P2-06 | Keyguard setting restored only on the host | Fixed | State is saved per role, prepared per role and restored per role in `finally`; one role's restore error does not skip the other and an absent setting is not written as `null`. | `LockDevice` tests |
| m-07 / P2-07 | Racy MediaSession and stale reply automation | Partially fixed | Every sampled MediaSession value now comes from one checked snapshot; hidden player controls, stale editor coordinates, repeated shade expansion and settings scroll position are handled. Fake-device coverage for every UI transition was not added. | `media_state_or_fail`, `remote_reply_editor` |
| P2-08 | Intermittent build-record timestamps | Not reproducible | Ten consecutive runs of `test_release_manifest.py` passed (`10/10 OK`); no production change was made. | `dist/review-remediation-242-*/build-record-10x.txt` |

## Local verification

Run directory: `dist/review-remediation-242-20261223-011559/` (ignored local output).

| Check | Baseline | Final | Result |
| --- | --- | --- | --- |
| JVM/Robolectric | 86 suites, 601 tests | 87 suites, 654 tests, 0 failures, 0 errors, 0 skipped | Passed |
| Python tooling | 54 tests | 85 tests | Passed |
| Locale parity | passed | passed | Passed |
| Lint | 0 errors | 0 errors, 57 warnings, 5 hints | Passed |
| ktlint / detekt | passed | passed | Passed |
| Debug app and androidTest APKs | built | built | Passed |
| Coverage (JaCoCo, `check_coverage.py`) | not recorded in this pass | 35.28% lines against the 27% gate | Passed |
| `test_release_manifest.py` repeatability | intermittent in older reviews | 10 of 10 runs OK | Not reproducible |

The final JVM run was `--rerun-tasks`. Targeted suites during the pass covered
`TcpLinkTest` (16 TCP tests), `TcpOwnershipTest`, `TcpServerTest`,
`BoundedRoomStoreTest`, `PlaybackControllerTest`, `DiagnosticsLogTest`,
`ChatRepositoryTest` and `NotificationReplyPolicyTest`.

No instrumentation, signed matrix or 30-minute soak was run in this pass, so no
device result is claimed for the changed tree.

## Historical evidence and its limits

- `dist/acceptance/242-66171cf/STOPPED.txt` records a stopped run with
  `l01_soak: NOT COMPLETED` and `matrix: NOT COMPLETED`, while its `matrix.json` records
  `L-01: passed` with `duration_s = 1819.22` and 14 exchanges. The overall matrix result is
  `incomplete`; only U-01, U-02, U-03, C-01, C-02, C-03 and L-01 are marked passed.
  An independent validation with the current tools rejects this archive because it is
  schema 4 and the current contract is schema 6 (`REPORT_SCHEMA = 6`). The archive was not edited. It describes
  the earlier `66171cf` tree, not the uncommitted changes above.
- The earlier L-01 pass in `dist/acceptance/242-f0e0fb0/matrix.json` ran on a different APK
  SHA and is diagnostic only.
- Results recorded for `41cfcff` or `66171cf` do not confirm the changed tree.

## Later device pass (2026-12-23, on top of `8f38559`)

A second pass continued from `8f3855908f7aab6df436535410bc0ddb23bf48ad` with the uncommitted
keyguard-media runner changes already in the tree. On a fresh windowed AVD pair
(`tc-1222-31`/`tc-1222-36`, `-wipe-data`, guest on `AndroidWifi`) with a candidate build:

- **M-01 PASS.** Both directions observed `✓✓` while the receiver was away from Chat and
  `✓✓ read` after it opened the full Chat (host→guest 11.5 s/23.2 s, guest→host 12.0 s/23.3 s to the
  respective confirmations), then edit, reaction, reply, delete, photo, return to video and
  chat process-death recovery with changed PIDs on both roles.
- **C-04 PASS.** Same room identity before and after, observed disconnection, the offline message
  enqueued and shown «not sent», automatic reconnect on restored Wi-Fi, single delivery of the
  queued marker, playback resynchronization and bidirectional recovery without visible duplicates.
- **Defect found and fixed (guest reconnect).** After `svc wifi disable → enable` the guest stayed
  «Communication lost / not connected» indefinitely: `GuestConnector` erased the host address from
  the room code after every third failure and then depended on UDP broadcast discovery, which never
  answers between the two emulators. The connector now retries `payload.hostAddress` before
  discovery rounds (alternating as addresses rotate), covered by a new `GuestConnectorTest` case.
  No acceptance criterion was loosened: status is bound to the last bubble carrying a repeated
  marker, the receiver must reach the full Chat composer (the player dock sends no read receipt),
  the edit composer is verified empty before typing, and navigation uses one UI dump per action.
- **Local gates on the changed tree:** JVM/Robolectric 659 tests in 87 suites, 0 failures/errors/skips;
  JaCoCo line coverage 35.26% (gate 27%); Python tooling 95 tests; locale parity; lint 0 errors;
  ktlint and detekt passed; debug and androidTest APKs assembled. These supersede the counts in the
  table above.

These probe results describe the candidate tree, not the final production APK. They do not replace
the gates below, and old reports remain bound to their own APK SHA.

## Final status (2026-12-23): R-03 removed, HOLD lifted

The owner removed finding **R-03** (signed production artifact, build record and signed acceptance
matrix) from the 2.4.2 release scope and lifted **HOLD** after the remaining independent-review
findings R-01–R-12 (except R-03) were fixed in the working tree.

The final integrated tree carries fixes for R-01, R-02, R-04, R-05, R-06, R-07, R-08, R-09, R-10,
R-11 and R-12 with focused regression tests. After the subsequent 2026-12-24 full-code review pass
(F-01–F-54 fixed locally, including residuals in R-02/R-04/R-05/R-08/R-09/R-10/R-11), final local
verification: JVM/Robolectric **697/697** tests in 0 failed/errors/skipped, Python tools **114/114**,
JaCoCo line coverage **35.76%** (gate 27%), locale parity, lint **0 errors / 60 warnings / 5 hints**,
ktlint, detekt, debug and androidTest APK builds passed. Release status: **READY** under the owner decision. No tag, push or GitHub publication
was made in this pass. Hosted CI, Dependency Review, CodeQL Kotlin analysis and the final
production-artifact/build-record/signed-matrix/manifest checks remain outside this local
verification and are not release blockers after the owner's removal of R-03; hosted checks are
recommended post-release verification for 2.4.2 and remain gates for future releases. The 2.4.2
tag uses the simplified annotated-tag procedure in [RELEASE.md](../../RELEASE.md#242-only-tag-procedure-r-03-excluded-owner-decision-2026-12-23) instead of `release_manifest.py create`.
