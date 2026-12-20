# Proof of runs 12/14/2026
The directory was moved from the temporary `C:\Temp\tc-g31-1412` so that the results of
were opened from a clean copy of the repository. Base - `707d3b7` plus local
diff G3; the data refers to the local debug build, not to the release signature.
## G3.1. History stability
| Catalog | Attempts | Composition | Result |
|---|---:|---|---|
| `run1` … `run20` | 20 (`run1` is left in the repository, the rest are duplicates and were deleted during the 2.4.1 cleanup) | one XML, 3 tests `HistoryRecoveryTest` | 0 failures, 0 errors, 0 skipped |
| `run21` … `run23` | 3 | 57 XML, 420 tests | 0 failures, 0 errors, 0 skipped |
| `before.xml` | 1 | original failure | 1 failure: `expected:<[seed, z, a]> but was:<[seed, a, z]>` |
The original failure was reproduced with the same timestamps and IDs `z`, `a`;
detailed analysis - in
[report 14.12](../2026-12-14-local-regression.md#g31-why-did-the-ordering-check-fail).
## G3.2. Instrumented tests

`TEST-TrainChat_API31(AVD) - 12.xml` and `TEST-TrainChat_API36(AVD) - 16.xml`:
8 tests each, 0 failures/errors/skipped, including
`libraryToolbarOpensSystemDocumentPicker` and both
`ReleasedHistoryMigrationTest`.
Final repeat 14.12 after stabilization the permissions dialog also gave
8/8 on both APIs; its XML remains in `app/build/outputs/androidTest-results`
and is rebuilt by command `connectedDebugAndroidTest`.
## G1. Historical series 14.12
Catalogues `normal-1`, `normal-2`, `power-saving-1`, `power-saving-2`
contain `metadata.json`, calibrations, `playback.tsv` and `analysis.txt`
(if it was created). In `power-saving-1` a run with p95 of 213 ms was recorded, due to which the series was not counted. `normal-3` - aborted attempt:
has metadata and calibrations, but not `playback.tsv`. was added after it, the series was stopped.
Challenging series with events and tracks - in
[playback-2026-12-14-final](../playback-2026-12-14-final/README.md).
## Limitations
- All runs were performed on emulators; physical phones did not participate.
- Temporary `*.log`, `*.err` and auxiliary PowerShell scripts not
were migrated. XML, TSV, JSON and `analysis.txt` are sufficient for recalculation of
p95 by the command `tools/playback_trace.py`.
-APK series - `a563c6d0c8e4bd398ed97250aaefe4dbc06a6b2ca87daae16321e150ec57fac5`
(build 13.12, used in measurements 14.12).
