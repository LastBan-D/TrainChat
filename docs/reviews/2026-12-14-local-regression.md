# History, Android and synchronization - 12/14/2026
Local tree based on `707d3b7` with G3 transfers, then local
integration into the `plan/2.4-stage2` branch from `origin/master` (`2b0ef4c`).
14.12 completed G3.1, automatic and manual part G3.2 and qualifying series G1.
Windows, JBR 25.0.4.1, Gradle 9.9.3. The results were obtained on the working tree
before integration; assembly from a clean copy of the final branch has been verified separately.
Data does not relate to the release signature.
## G3.1. Why did the ordering check fail?
fail? In the initial run, after the seed, IDs with the beginnings `52ed…`, `3540…`,
were expected, and `3540…`, `52ed…` were considered. There are no timestamps in that XML.
To reproduce in the previous test, `clock = { 2000L }` and two
consecutive IDs `z`, `a` are specified. The first entry is blocked until
sends the second message and queues the transition to C. The result before editing
waiting is `expected:<[seed, z, a]> but was:<[seed, a, z]>`.
[ChatRepository](../../app/src/main/java/dev/trainchat/chat/ChatRepository.kt)
when adding and merging history, it sorts by time, then by ID.
In the controlled case, the order is already visible in memory when the first
record is locked. A disk error is not required to explain the inversion. The time of the original
failure cannot be restored, but the mechanism is reproduced using the same transitions.
| Time after seed (1000 ms) | Submit | In memory, when read by new storage and when returned to A |
|---|---|---|
| 2000, 2001 | z, a | seed, z, a |
| 2000, 2000 | z, a | seed, a, z |
| 2000, 2000 | a, z | seed, a, z |
[HistoryRecoveryTest](../../app/src/test/java/dev/trainchat/data/HistoryRecoveryTest.kt)
tests all rows, including active C, blank screen, and empty histories B and C.
Undo transition also uses a managed clock. In
[ChatRepositoryTest](../../app/src/test/java/dev/trainchat/chat/ChatRepositoryTest.kt)
, delivery to the recipient in reverse order of ID with equal time is separately checked.
Adjacent checks with predefined labels and single IDs are left as is.
Data format, sort order, write lock and exact list checks are preserved.
## G3.2. Tests
- `:app:connectedDebugAndroidTest --no-configuration-cache` - API 31 (Android 12)
and API 36 (Android 16), 8 out of 8. Each passed six MainActivitySmokeTest,
including libraryToolbarOpensSystemDocumentPicker, and two ReleasedHistoryMigrationTest.
There are no errors, crashes or omissions in XML.
- The first ktlint check indicated three line breaks in the new tests.
After formatting, ktlintCheck, detekt and lintDebug passed.
- To repeat the series from PLAN.md, use filter
`--tests '*HistoryRecoveryTest.*DuringSave*'`. Each run includes three rows of the table.
- 20 runs of 3 tests and three full runs of 420. All XML is checked, there are no errors or omissions.
Added two equal label checks and one recipient check. Python - 7 of 7.
- In the first run of 14.12 on API 36, `mediaPermissionDeniedShowsRetryError`:
`UiObject2.click()` crashed until the dialog input channel appeared
(`NO_INPUT_CHANNEL`), the dialogue remained open. The `denyPermissionDialog`
assistant now repeats the click until the permission window closes. After a clean
installation of both packages, the final replay gave 8/8 on APIs 31 and 36. The reason
for the first crash was test race, not application behavior.
## G1. Local replay on two APIs 36
TrainChat_API36b - host, TrainChat_API36 - guest. Methodology and video from
[run 12/13](playback-2026-12-13-local/README.md). SHA-256 APK
`a563c6d0c8e4bd398ed97250aaefe4dbc06a6b2ca87daae16321e150ec57fac5`.
XML and traces locally in `C:\Temp\tc-g31-1412`. The first runs coincided in time with the JVM tests.
| Run | Mode | p95 raw / calibrated, ms | Host/guest slope | Sustainable series after seek | After stopping, ms |
|---|---:|---|---|---|---:|
| normal-1 | 138 | 65 / 65 | 0.999915 / 1.000081 | 0.37 s | -12 |
| power-saving-1 | 138 | 213 / 213 | 1.000299 / 0.999906 | not confirmed | -4 |
| normal-2 | 137 | 70 / 70 | 0.999946 / 0.999969 | 0.41 s | -18 |
| power-saving-2 | 138 | 26 / 26 | 1.000056 / 1.000048 | 0.34 s | -24 |
In power-saving-1 at about 15.7 s, the guest position was delayed by 25321 ms
during buffering, then the lag remained about 210 ms before the pause.
The solution in guest-sync.tsv does not prove the use of rewind. Medians at the
pause in the historical series: −28 / −117 / −64 / −62 ms; the table column
above shows the values ​​after stopping both players. After the series,
was added to collect Player.Listener events in the instrumental APK; the old series
has been stopped, so `host-events.tsv` and `guest-events.tsv` for it
are missing.
### Test series
Series 14.12 after stopping JVM tests and Gradle was performed on the same pair.
The bench limits are fixed before the first run: RTT ≤ 50 ms, slope
0.9990–1.0010, p95 calibration remainder ≤ 15 ms, at least 120 sample pairs.
All four runs are valid, p95 67 / 28 / 36 / 19 ms, criterion G1 fulfilled.
Metadata, calibrations, traces and events - in
[test series report](playback-2026-12-14-final/README.md).

APK test series - `625e8b92a005a2d8e7bd89f7dccd8f6823ba6e72774c8d3d672ea52653f33483`
(current debug rebuild). The hash is different from `a563…`, so the results of the
old and new APK are not mixed.
## G2. Local integration
Fork `plan/2.4-stage2` created from `origin/master` (`2b0ef4c`); local
changes are cherry-picked and divided into commits:
| Commit | Contents |
|---|---|
| `411785d` | separation of connection, history, screens and player, unit- and androidTest |
| `23ef3dc` | suffix `-dev` and SHA in the name of CI artifacts |
| `7830492` | `tools/playback_probe`, p95 analyzer and tests |
| `9daa53e` | `PLAN.md`, reports, evidence and release materials |
| `4f7fe9a` | TSV attribute for `git diff --check` |
| next | two docs commits with test results |
Old `PLAN-2026-12-13.md`, `PLAN-2026-12-14.md` and `PLAN-DEEPSEEK.md`
deleted; `PLAN-NEXT.md` has been replaced by `PLAN.md`. `keystore.properties`, `*.jks`,
`local.properties`, `build/`, `dist/` and temporary reports were not included in the diff.
`git diff --check origin/master...HEAD` - without errors, a total of 453 files.
A clean copy of HEAD in `C:\Temp\TrainChat-clean`: 420 unit tests with `--rerun`
(0 failures/errors/skipped), lint, ktlint, detekt, `assembleDebug` and
`assembleDebugAndroidTest` successful. SHA-256 debug APK matched the working
tree - `625e8b92…f33483`. On the final branch, instrumentation gave 8/8
on API 31 and 8/8 on API 36. Push and PR were not executed: the owner's decision is needed; upstream from the local branch has been removed.
## Artifacts
- [Evidence G3.1, G3.2 and historical series G1](2026-12-14-evidence/README.md)
- XML, calibrations, `playback.tsv`, metadata; transferred from the temporary
`C:\Temp\tc-g31-1412`, the catalog is opened from a clean copy.
- [Test series G1](playback-2026-12-14-final/README.md) - four runs of
with stand boundaries, `metadata.json`, calibrations and player events.
- Initial G3.1 failure - [before.xml](2026-12-14-evidence/before.xml).
- G3.2 - [API 31](<2026-12-14-evidence/TEST-TrainChat_API31(AVD) - 12.xml>)
and [API 36](<2026-12-14-evidence/TEST-TrainChat_API36(AVD) - 16.xml>).
- `normal-3` in the old directory - aborted attempt without `playback.tsv`;
is not included in the count.
