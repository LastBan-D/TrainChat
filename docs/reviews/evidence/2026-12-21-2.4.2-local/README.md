# 2.4.2 local remediation evidence (2026-12-21)

> **Historical evidence (superseded 2026-12-23).** The HOLD statements below describe the state when this evidence was collected. The owner decision of 2026-12-23 removed R-03 (signed production artifact, build record and signed acceptance matrix) from 2.4.2 scope, lifted HOLD and set release status to READY; hosted CI and CodeQL Kotlin analysis are recommended post-release checks for 2.4.2 and remain gates for future releases. See [PLAN.md](../../../../PLAN.md#owner-decision-2026-12-23-r-03-removed-hold-lifted) and [RELEASE.md](../../../../RELEASE.md#242-only-tag-procedure-r-03-excluded-owner-decision-2026-12-23).

This directory records local debug evidence from the uncommitted working tree on `release/2.4.1` at `248811d`. It is **not** final acceptance: the final clean commit, signed APK/AAB/mapping build record, hosted CI runs, signed 12-row matrix and signed L-01 soak still do not exist, so release 2.4.2 remains on HOLD.

## Files

- `storage-report.json` — validated debug L-01 storage report (`LargeHistoryMeasurementTest`) with 1,000 / 2,500 / 5,000 message workloads and both 5,000-message legacy migration formats on API 31 and API 36. It passes `validate_storage` against `tools/acceptance_policy.json`.
- `l01-api-31-instrumentation.txt` and `l01-api-36-instrumentation.txt` — raw L-01 status bundles used to build the storage report.
- `qr-fixture.json` — `PairingQrAcceptanceTest` payload round trip on API 31 and 36 (identical payload SHA-256).
- `notification-fixture.json` — `NotificationStaleReplyTest` debug fixture for stale room, stale process, missing context and fresh valid reply.
- `artifact-identities.json` — debug APK and test APK hashes used by the evidence above.

The latest full connected-test report is under ignored `app/build/reports/androidTests/connected/debug/` and its result files are under `app/build/outputs/androidTest-results/connected/debug/`. The raw L-01 bundles used for the tracked storage report are included here.

## Local check results

- JVM/Robolectric: 569 tests in 81 suites, 0 failures, 0 errors, 0 skipped; JaCoCo line coverage 34.57% against the 27% gate.
- Python: 46 tests passed. Locales: `check_locales.py` passed.
- Lint: 0 errors, 58 warnings, 5 hints. ktlint and detekt passed.
- Debug instrumentation: 25/25 passed on both API 31 (`emulator-5554`) and API 36 (`emulator-5556`).
- Debug app APK: 71,224,478 bytes, SHA-256 `7654f06449764fad2b4a8adc0fdf7ad06fce24b642217fac868407419a38ee8c`.
- Debug test APK: 2,977,658 bytes, SHA-256 `d6baf1fc35b75f0ce3e48d54486d3adfc95954b3fee46316325b65d6111e3218`.

## Measured storage and migration (milliseconds / MiB)

See `storage-report.json` for the full values. Summary from the API 31/36 full instrumentation run:

| API | Workload | Encrypted MiB | Write s | Open ms | Read s | Max PSS Δ MiB |
|---|---|---:|---:|---:|---:|---:|
| 31 | 1,000 / 100 photos | 9.90 | 2.77 | 128 | 1.11 | 75.7 |
| 31 | 2,500 / 250 photos | 24.76 | 6.19 | 212 | 2.26 | 13.2 |
| 31 | 5,000 / 500 photos | 49.52 | 12.63 | 310 | 4.52 | 23.2 |
| 36 | 1,000 / 100 photos | 9.89 | 3.36 | 273 | 1.80 | 37.2 |
| 36 | 2,500 / 250 photos | 24.73 | 8.29 | 186 | 3.32 | 9.6 |
| 36 | 5,000 / 500 photos | 49.47 | 15.47 | 348 | 6.18 | 7.7 |
| 31 | 2.3.3 single-file migration | 48.73 | — | 16.10 | — | 111.5 |
| 31 | 2.4.1 per-room migration | 48.73 | — | 14.37 | — | 114.9 |
| 36 | 2.3.3 single-file migration | 48.68 | — | 20.21 | — | 112.6 |
| 36 | 2.4.1 per-room migration | 48.68 | — | 18.19 | — | 107.2 |

All six new-format workloads and both migration formats verified all messages and photos after reopening; legacy sources were removed only after staging verification and atomically renamed active storage. Policy limits are 25 s / 25 s / 40 s write and read, 5 s open, 64 MiB file and 128 MiB PSS delta for new-format workloads; migration is limited to 60 s and 160 MiB PSS delta per 5,000-message snapshot.
