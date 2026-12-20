# Stage 3. Local checks 2.4.0 - 12/14/2026
The working tree was checked based on `db4d650` (already merged into `origin/master`
via PR #4). PR branch: `plan/2.4-release` from `origin/master` (`c01f7e4`).
Checks performed on the final tree after the version was raised to `2.4.0 / 36`.
Local logs: `C:\Temp\tc-release-240\stage3\2026-12-14-01`.
## Checks
| Team | Result |
|---|---|
| `:app:testDebugUnitTest --rerun` | 420 tests, 0 failures, 0 errors, 0 skipped |
| `:app:lintDebug` | 0 errors, 20 warnings, 4 hints |
| `:app:ktlintCheck` | successful |
| `:app:detekt` | successful |
| `:app:assembleDebug` | successful, `2.4.0-dev (36)` |
| Python `unittest discover -s tools` | 7/7, OK |
| `:app:connectedDebugAndroidTest` | API 31 - 8/8, API 36 - 8/8, exit 0 |
Unit XML: 57 files, 420 `testcase`; `ConnectionManagerTest` included
`first signed chat after welcome crosses the room with its author` and
`late handshake of stale attempt does not close new session`.

Instrumented XML: `TEST-TrainChat_API31(AVD) - 12.xml` and
`TEST-TrainChat_API36(AVD) - 16.xml` - 8 tests each, 0 failures/errors/skipped;
`test-result-exit-code.txt` - `0`. The run was on a clean installation of the application
and test APK.
Lint: the previous report `2026-12-13-local-verification.md` recorded only
`0 errors`; The number of warnings is not recorded there. The current value is
20 warnings, 4 hints, no errors. `RELEASE.md` requires not to exceed the
fixed number; the base number is missing from the report, this is noted for PR.
## Debug APK
| Parameter | Value |
|---|---|
| Path | `app/build/outputs/apk/debug/app-debug.apk` |
| Version | `2.4.0-dev` (`versionCode 36`) |
| Size | 54,005,731 bytes |
| SHA-256 | `E2FABA379354D98FC57CACE912C705C3A32DF9388020E466E9C0793C8DCACDEB` |
After raising the version unit, lint, ktlint, detekt, assembleDebug and instrumented
were run again on this tree.
## P-02 manually on debug emulators

1. API 31 and API 36 selected `clip.mp4`; both sides showed "Synchronously".
2. On API 36, `alternate.mp4` is selected. Both sides showed "Miscellaneous Files" and
a hint with the other party's file name (`clip.mp4` / `alternate.mp4`).
3. After returning to `clip.mp4` the status is again “Synchronous”.
4. Pause/seek: after `+10` API 36 showed “Synchronously · +141 ms”, at the end of the file -
“Synchronously · +66 ms”, positions 0:59 and 1:00. The complete matrix P-01/P-02
is repeated on the signed candidate in stage 6.
## Version and documents
- `app/build.gradle.kts`: `versionName = "2.4.0"`, `versionCode = 36`.
- `CHANGELOG.md`: section 2.4.0 with checks and incompatibility with 2.3.3.
- `docs/releases/2.4.0.md`: candidate status, checks, QR stand limitation.
- `README.md`: version 2.4.0, check results and the need to update both
devices.
## Remaining until the completion of the stage
- PR regarding the current `origin/master`, description of corrections and
manual checks.
- Mandatory CI and SHA statuses of the accepted commit.
- G5: check if CodeQL is included in the mandatory statuses; locally `gh` CLI
is not installed, the rules of the branch need to be looked at GitHub.
- After merge - assembly of the signed candidate from the accepted SHA (stage 4).
