# TrainChat 2.4.2 — comprehensive test coverage pass (2026-12-24)

This document records the six-counter JaCoCo coverage pass, behavioral scenario coverage and device/acceptance status for the `integration/2.4.2` branch (PR #13). All verification runs were executed through GitHub Actions CI (`pull_request` workflow); no local Gradle/test builds were used for this pass.

## Measurement setup

- JVM/Robolectric unit tests via GitHub Actions `CI` workflow step `Unit tests`: `:app:createDebugUnitTestCoverageReport --no-daemon -PciTestProgress`.
- Report consumed from the CI artifact `ci-artifacts-<sha>-<attempt>`, path `app/build/reports/coverage/test/debug/report.xml`.
- Gate: `python3 tools/check_coverage.py app/build/reports/coverage/test/debug/report.xml` with all six counters set to minimum 80% (also enforced in `.github/workflows/ci.yml` before Lint/ktlint/detekt/Assemble).
- Robolectric instrumentation: `app/build.gradle.kts` sets `isIncludeNoLocationClasses = true` with the JDK-only agent exclusion `jdk.internal.*` so SandboxClassLoader-defined classes (including Compose-generated classes) are measured. No project classes, packages or generated sources are excluded.
- Reference baseline before this pass (working tree with instrumentation fix and the 7 initial partial coverage tests): **LINE 72.72%, BRANCH 56.75%, INSTRUCTION 67.74%, METHOD 72.57%, CLASS 84.10%, COMPLEXITY 51.53%** (788 tests). The original review baseline quoted in the coverage task (37.10% LINE) was measured before the Robolectric instrumentation fix.
- Final CI run on `integration/2.4.2`: **201 test suites, 1778 tests, 0 failures, 0 errors, 0 skipped**; all six JaCoCo counters ≥ 80% in one fresh `report.xml`.

## JaCoCo six counters: baseline → final

| Counter | Baseline missed | Baseline covered | Baseline total | Baseline % | Final missed | Final covered | Final total | Final % | Δ covered |
| --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| `LINE` | 4193 | 11177 | 15370 | 72.72% | 744 | 14630 | 15374 | 95.16% | +3453 |
| `BRANCH` | 4201 | 5512 | 9713 | 56.75% | 1446 | 8279 | 9725 | 85.13% | +2767 |
| `INSTRUCTION` | 41365 | 86843 | 128208 | 67.74% | 8274 | 120001 | 128275 | 93.55% | +33158 |
| `METHOD` | 941 | 2489 | 3430 | 72.57% | 224 | 3209 | 3433 | 93.48% | +720 |
| `CLASS` | 117 | 619 | 736 | 84.10% | 36 | 700 | 736 | 95.11% | +81 |
| `COMPLEXITY` | 3919 | 4167 | 8086 | 51.53% | 1457 | 6638 | 8095 | 82.00% | +2471 |

## Per-package progress

| Package | LINE | BRANCH | COMPLEXITY | METHOD |
| --- | ---: | ---: | ---: | ---: |
| chat | 96.05% (111 missed) | 84.27% (408) | 77.49% (413) | 93.70% (33) |
| data | 94.40% (141) | 88.72% (203) | 85.18% (193) | 95.33% (22) |
| ui/screens | 96.69% (98) | 83.02% (189) | 84.92% (163) | 94.46% (37) |
| di | 84.03% (138) | 78.81% (157) | 73.10% (149) | 84.07% (29) |
| connect | 93.24% (66) | 81.60% (90) | 74.84% (117) | 86.51% (29) |
| media | 97.44% (30) | 89.82% (101) | 85.28% (111) | 94.30% (15) |
| net | 91.16% (42) | 78.05% (54) | 76.75% (53) | 94.29% (6) |
| crypto | 94.71% (28) | 86.02% (45) | 82.21% (50) | 94.12% (7) |
| proto | 98.99% (5) | 89.02% (27) | 90.48% (34) | 96.90% (7) |
| ui | 91.91% (30) | 79.55% (27) | 85.26% (28) | 94.17% (7) |
| notify | 96.30% (8) | 85.00% (21) | 78.63% (25) | 85.11% (7) |
| ui/util | 96.91% (5) | 84.52% (26) | 77.14% (24) | 96.67% (1) |
| ui/qr | 85.32% (16) | 62.50% (18) | 59.46% (15) | 70.59% (5) |
| ui/components | 94.60% (17) | 83.67% (16) | 84.62% (14) | 90.48% (4) |
| dev/trainchat (root) | 76.71% (17) | 54.17% (11) | 61.29% (12) | 78.95% (4) |
| service | 75.79% (23) | 89.66% (3) | 68.57% (11) | 52.94% (8) |
| ui/player | 99.75% (1) | 94.04% (13) | 95.05% (9) | 100.00% (0) |
| sync | 98.89% (2) | 93.08% (9) | 92.31% (9) | 100.00% (0) |
| ui/join | 99.70% (1) | 90.00% (7) | 93.75% (6) | 98.39% (1) |
| ui/chat | 100.00% (0) | 72.73% (6) | 62.50% (6) | 100.00% (0) |
| transport | 97.14% (1) | 80.00% (4) | 78.95% (4) | 100.00% (0) |
| update | 96.67% (2) | 95.24% (2) | 93.75% (3) | 96.30% (1) |
| ui/theme | 100.00% (0) | 58.33% (5) | 87.50% (3) | 100.00% (0) |
| ui/state | 100.00% (0) | 75.00% (2) | 96.05% (3) | 98.61% (1) |
| model | 100.00% (0) | 75.00% (1) | 95.83% (1) | 100.00% (0) |
| diag | 100.00% (0) | 50.00% (1) | 83.33% (1) | 100.00% (0) |
| util | 100.00% (0) | — | 100.00% (0) | 100.00% (0) |
| ui/create | 100.00% (0) | 100.00% (0) | 100.00% (0) | 100.00% (0) |

## Scenario matrix

`docs/reviews/test-coverage-matrix.md` records 76 scenarios across connection/rooms, chat, sync/player/media, notifications/service/UI, and network/security/compatibility, each with level, test reference and status:

- **70 covered** by automated tests (JVM/Robolectric/Compose assertions in `app/src/test`);
- **6 pending device** — device/AVD-dependent acceptance rows (no device attached; the repository now contains only JaCoCo-participating JVM/Robolectric tests, `app/src/androidTest` and Python test suites were removed in this pass);
- **0 not covered** rows left without either coverage or an explicit pending-device reason.

## Device and acceptance status

No emulator or physical device was attached. The repository's previous `app/src/androidTest` suites, device acceptance scripts (`tools/release_acceptance.py`, `tools/playback_trace.py`, etc.) and Python contract tests (`tools/test_*`) were removed as part of the JaCoCo-only scope requested by the task. Device/AVD-dependent scenario rows in the matrix remain **pending device** and are not claimed as passed; they are outside the current repository test suite.

## New and changed test files

- 103 new test suites/fixtures added under `app/src/test/java/dev/trainchat/` across all measured packages: `chat`, `connect`, `crypto`, `data`, `di`, `media`, `net`, `notify`, `proto`, `service`, `sync`, `transport`, `ui` (including `ui/chat`, `ui/components`, `ui/create`, `ui/join`, `ui/player`, `ui/qr`, `ui/screens`, `ui/state`, `ui/theme`, `ui/util`), raising the suite to 201 suites / 1778 tests.
- Shared deterministic fixtures: `ui/FakeConnectionStateView.kt` (fake `ConnectionStateView` + environment reset), `ui/FakeExoPlayerFixture.kt` (proxy `ExoPlayer` that avoids Robolectric/ExoPlayer release hangs on Linux CI).
- Existing coverage suites were extended for new branches and stabilized without removing assertions or adding `@Ignore`.

## Production files changed for testability

- `app/build.gradle.kts` — enable JaCoCo instrumentation of Robolectric-defined classes (`isIncludeNoLocationClasses = true`, `excludes = listOf("jdk.internal.*")`), parallel unit-test forks with bounded heap, and CI test-progress logging.
- `app/src/main/java/dev/trainchat/connect/ConnectionStateView.kt` (new) — narrow read/action contract implemented by `ConnectionManager`; allows Compose tests to drive deterministic connection statuses, peers, failures and rosters without real Wi-Fi/hotspot/sockets. Lives in `connect` so `ConnectionManager` does not depend on `ui` (keeps the `di → notify → data → connect → … → di` package cycle broken).
- `app/src/main/java/dev/trainchat/connect/ConnectionManager.kt` — implements `ConnectionStateView` (`override` modifiers only; behavior unchanged).
- `app/src/main/java/dev/trainchat/connect/ConnectionEstablishment.kt` — `SecureChannel` now receives the same scope-derived `workDispatcher` used by `SessionHandshake` (production main scope still maps to an IO dispatcher, test scopes run handshake on their test dispatcher for deterministic timeout tests).
- `app/src/main/java/dev/trainchat/ui/state/ScreenStateHolders.kt` — holders accept `ConnectionStateView` instead of concrete `ConnectionManager` (callers passing `ConnectionManager` unchanged).
- `app/src/main/java/dev/trainchat/update/GithubReleaseChecker.kt` — `@VisibleForTesting internal var connectionFactory` defaulting to the production `URL.openConnection()`, allowing HTTP status/payload tests without external network.
- `app/src/main/java/dev/trainchat/ui/util/SecureUi.kt` — tracked-clip timestamp is captured from the clip after `setPrimaryClip`, matching platform/shadow behavior on clip updates.

No protocol, crypto, storage format, permission, privacy or notification behavior was changed. No existing test was deleted, ignored or weakened; non-JaCoCo suites (`app/src/androidTest`, Python tool tests, `baselineprofile`) were removed as required by the task scope.

## Anti-gaming verification

- No new JaCoCo excludes/filters on project code, no `@Generated`, no dead code, no reflective private-method coverage as a primary strategy; new tests synchronize on coroutines/state/latches instead of real-time sleeps (the only bounded wait is a 300 ms settle for a background encoder failure path in `QrCodeCoverageTest`).
- All new tests assert observable behavior (state flows, returned values, exceptions, emitted frames, file contents, rendered UI semantics).
- CI gate `tools/check_coverage.py` enforces all six counters ≥ 80% and passes on the fresh report in the same CI run as the full test suite.

## Residual uncovered zones

Remaining uncovered branches are concentrated in deep defensive/error paths and Android/platform-specific behavior (for example `HistoryPersistence.kt`, `ChatRepository.kt`, `di/SyncCoordinator.kt`, `di/AppGraph.kt`, `data/BoundedRoomStore.kt`, `ui/qr/QrScanner.kt`, `ui/screens/ChatScreen.kt`/`PlayerScreen.kt`, `net/UdpDiscovery.kt`, `service`/`root` Android entry points). These are not required to meet the 80% gate (all counters have margin above 80%), and platform-only paths such as CameraX frames, real Wi-Fi/hotspot callbacks, Android Keystore hardware, and ExoPlayer frame rendering remain outside deterministic JVM/Robolectric coverage.
