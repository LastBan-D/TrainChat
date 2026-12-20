# Local candidate 2.4.0 from `afe163b`
- Original commit: `1e1d463` (docs-only on top of `586e1d0`, application code
is identical to `afe163b`/`b7d8b84`).
- APK: `app-release.apk`, SHA-256
`7546850cb5b4a5331b8d9715a414870e104f17245bc21e5a16478d557bed7efa`,
6 842 259 bytes.
- AAB: `app-release.aab`, SHA-256
`831d9e0af7d0b315bdfa04411803faa2687d63e07af036f8ee1d63f6dc61bc40`,
9 112,068 bytes.
- Previous build from `afe163b`: APK `8edb0813…`, AAB `1105fc6e…`;
differed only in `META-INF/version-control-info.textproto` (commit SHA).
- Signature certificate: CN=TrainChat, SHA-256
`57924ea72ad0e2a935d0d7928acc9275f1c3e767f8c0600db5e0418ff1cb7d9d`
(matches 2.3.3 and the expected production certificate).
- R8 mapping: 74,294,214 bytes (included in the candidate archive as `mapping.txt`).
## Checks completed
| Check | Result |
|---|---|
| `verify-release-apk.sh` | `dev.trainchat`, 2.4.0 / versionCode 36, minSdk 31, v3, certificate CN=TrainChat, 16 permissions, `WAKE_LOCK` missing, size 6 842 259, SHA-256 matched |
| `jarsigner -verify` AAB | exit code 0; warnings about `JarInputStream` are standard for signed AAB (as in audit 12/15) |
| `bundletool validate` | successful |
| `bundletool dump manifest` | `package="dev.trainchat"`, `versionCode="36"`, `versionName="2.4.0"`, compileSdk 37 |
| AAB contents | there are `BUNDLE-METADATA/.../proguard.map`, `baseline.prof`, `dependencies.pb` |
| JVM unit/Robolectric | 505 tests, 0 failures, 0 errors, 0 skipped (`unit/`) |
| JaCoCo | 27.61% line coverage (gate 25% at the time of the run; report `coverage-report.xml` was regenerated and removed from tracked evidence when cleaned up 2.4.1) |
| Instrumentation | API 31 (`TrainChat_API31`): 16/16; API 36 (`TrainChat_API36b`): 16/16; 0 failures/errors/skipped (`instrumentation/`) |
| Python | 14/14; locale parity passed |
| lint/ktlint/detekt | successfully |
| Process-death smoke (debug) | API 31 and API 36: application returned to Home without empty chat |
| Release smoke (APK `8edb0813…` from `afe163b`) | Both AVDs have `TrainChat-2.3.3-release.apk` installed, then `adb install -r` APK 2.4.0; `versionCode=36`, `versionName=2.4.0`; cold start `Status: ok` (API 31 - 1078 ms, API 36 - 551 ms); restart 1012 ms / 380 ms; crash buffer is empty |
| Release smoke (APK `7546850c…` from `1e1d463`) | Installed on top of the previous 2.4.0 on both AVDs; cold start `Status: ok` (API 31 - 1111 ms, API 36 - 654 ms); `versionCode=36`, `versionName=2.4.0`; process-death smoke API 31/36 passed |
| Process-death smoke (release) | API 31 and API 36 passed (`--package dev.trainchat`) |
## Restrictions
- Full manual matrix `U-01…U-03`, `C-01…C-04`, `P-01/P-02`, `M-01`,
`N-01`, `L-01`, rotation and reactions/edits on this APK **not performed**.
- The safety of the completed history (messages/photos/reactions) when updating
from 2.3.3 was checked only by automatic tests, not manually by AVD.
- QR camera, Wi-Fi/hotspot/reconnect/approval, long session, full
RU/EN-review of screens and successful manual GitHub review on this APK not
confirmed.
- Hosted GitHub Actions on `586e1d0`: CI - Success
(https://github.com/LastBan-D/TrainChat/actions/runs/49639950751): `build`,
`instrumentation (31)`, `instrumentation (36)` with `generateBaselineProfile`,
benchmark and release smoke passed; Dependency Review passed. CodeQL
still crashes on external limitation: Kotlin 2.5.0 is not supported by
analyzer (github/codeql#23167). The commit `586e1d0` only changes
`gradle/verification-metadata.xml` (checksum for baselineprofile), the application code
is identical to `afe163b`.
- Tag, GitHub Release, merge to `master` and Play submission were not performed.
