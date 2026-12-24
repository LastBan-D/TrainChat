# TrainChat 2.4.2 — comprehensive test coverage pass (2026-12-24)

This document records the six-counter JaCoCo coverage pass, behavioral scenario coverage and device/acceptance status for the `integration/2.4.2` working tree. No push, tag or publication was performed.

## Measurement setup

- JVM/Robolectric unit tests via `:app:testDebugUnitTest --rerun-tasks`, report via `:app:createDebugUnitTestCoverageReport` at `app/build/reports/coverage/test/debug/report.xml`.
- Gate: `python tools/check_coverage.py ... --minimum-line-coverage 80 --minimum-branch-coverage 80 --minimum-instruction-coverage 80 --minimum-method-coverage 80 --minimum-class-coverage 80 --minimum-complexity-coverage 80`, also wired into `.github/workflows/ci.yml`.
- Robolectric instrumentation: `app/build.gradle.kts` sets `isIncludeNoLocationClasses = true` with the JDK-only agent exclusion `jdk.internal.*` so SandboxClassLoader-defined classes (including Compose-generated classes) are measured. No project classes, packages or generated sources are excluded.
- Reference baseline before this pass (working tree with instrumentation fix and the 7 initial partial coverage tests): **LINE 72.72%, BRANCH 56.75%, INSTRUCTION 67.74%, METHOD 72.57%, CLASS 84.10%, COMPLEXITY 51.53%** (788 tests). The original review baseline quoted in the coverage task (37.10% LINE) was measured before the Robolectric instrumentation fix.

## JaCoCo six counters: baseline → final

| Counter | Baseline missed | Baseline covered | Baseline total | Baseline % | Final missed | Final covered | Final total | Final % | Δ covered |
| --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| `LINE` | 4193 | 11177 | 15370 | 72.72% | TBD | TBD | TBD | TBD | TBD |
| `BRANCH` | 4201 | 5512 | 9713 | 56.75% | TBD | TBD | TBD | TBD | TBD |
| `INSTRUCTION` | 41365 | 86843 | 128208 | 67.74% | TBD | TBD | TBD | TBD | TBD |
| `METHOD` | 941 | 2489 | 3430 | 72.57% | TBD | TBD | TBD | TBD | TBD |
| `CLASS` | 117 | 619 | 736 | 84.10% | TBD | TBD | TBD | TBD | TBD |
| `COMPLEXITY` | 3919 | 4167 | 8086 | 51.53% | TBD | TBD | TBD | TBD | TBD |

## Per-package progress

(TBD — from `report.xml` after the final run.)

## Scenario matrix

`docs/reviews/test-coverage-matrix.md` records 77 scenarios across connection/rooms, chat, sync/player/media, notifications/service/UI, and network/security/compatibility, each with level, test reference and status:

(TBD — exact covered / pending device / not covered counts.)

## Device and acceptance status

No emulator or physical device was attached (`adb devices -l` reported an empty list). All `app/src/androidTest` suites, two-phase N-01 fixtures on API 31/36, mixed-version `release_acceptance.py` exchanges, `process_death_smoke.py`, `playback_trace.py` and L-01 soak/storage rows are **pending device** with that reason; they are not claimed as passed. All Python producer↔validator contract tests (`tools/test_*`) pass locally.

## New and changed test files

(TBD — full list with what each covers.)

## Production files changed for testability

- `app/build.gradle.kts` — enable JaCoCo instrumentation of Robolectric-defined classes (`isIncludeNoLocationClasses = true`, `excludes = listOf("jdk.internal.*")`).
- `app/src/main/java/dev/trainchat/connect/ConnectionStateView.kt` (new) — narrow read/action contract implemented by `ConnectionManager`; allows Compose tests to drive deterministic connection statuses, peers, failures and rosters without real Wi-Fi/hotspot/sockets. Lives in `connect` so `ConnectionManager` does not depend on `ui` (keeps the `di → notify → data → connect → … → di` package cycle broken).
- `app/src/main/java/dev/trainchat/connect/ConnectionManager.kt` — implements `ConnectionStateView` (`override` modifiers only; behavior unchanged).
- `app/src/main/java/dev/trainchat/ui/state/ScreenStateHolders.kt` — holders accept `ConnectionStateView` instead of concrete `ConnectionManager` (callers passing `ConnectionManager` unchanged).
- `app/src/main/java/dev/trainchat/update/GithubReleaseChecker.kt` — `@VisibleForTesting internal var connectionFactory` defaulting to the production `URL.openConnection()`, allowing HTTP status/payload tests without external network.

No protocol, crypto, storage format, permission, privacy or notification behavior was changed. No existing test was deleted, ignored or weakened.

## Anti-gaming verification

- No new JaCoCo excludes/filters on project code, no `@Generated`, no dead code, no reflective private-method coverage as a primary strategy, no `Thread.sleep` synchronization in new tests.
- All new tests assert observable behavior (state flows, returned values, exceptions, emitted frames, file contents, rendered UI semantics).

## Residual uncovered zones

(TBD — remaining branches/lines with reasons: Android Keystore hardware, CameraX preview/hotspot/Wi-Fi callbacks, ExoPlayer frame rendering, sharded-index rare corruption permutations, etc.)
