# TrainChat 2.4.0 release - 12/16/2026
- Merge PR #6: `master` = `e0f7b676372311be53feb57d53056a632c7b01e5`.
- Tag: `v2.4.0` on `e0f7b67`.
- GitHub Release: https://github.com/LastBan-D/TrainChat/releases/tag/v2.4.0
(Latest, attachment `TrainChat-2.4.0-release.apk`).
- APK from `master`: SHA-256
`c07f8a9c0a11b0a43c365c35cc9d561fd456a7d565aae3e00b1eabb8e3daa0ce`,
6,842,259 bytes.
- AAB from `master`: SHA-256
`23030ab761186471bb5b2d20251083be68027b1065477e51eebc597ab7f75d7d`,
9,112,067 bytes.
- Certificate: CN=TrainChat, SHA-256
`57924ea72ad0e2a935d0d7928acc9275f1c3e767f8c0600db5e0418ff1cb7d9d`.
## Checking the release APK
- `verify-release-apk.sh`: `dev.trainchat`, 2.4.0 / 36, minSdk 31, v3,
CN=TrainChat, certificate matched, 16 permissions, without `WAKE_LOCK`.
- `jarsigner -verify` AAB — exit 0; `bundletool validate` - successful;
manifest `dev.trainchat` / 2.4.0 / 36.
- `curl` downloaded asset published from GitHub Release: SHA-256 matched
(`c07f8a9c…`), size 6,842,259 bytes; asset SHA-256 on the Release
page matched.
- On both AVDs (`TrainChat_API31`, `TrainChat_API36b`): clean installation
`TrainChat-2.3.3-release.apk` → `adb install -r` published APK → launch
`Status: ok` (API 31 - 1288 ms, API 36 - 583 ms), `versionCode=36`,
`versionName=2.4.0`; process-death smoke passed.
- Hosted CI on PR #6 (`0bce440`): `CI` - Success (build, instrumentation 31/36
with `generateBaselineProfile`, benchmark and release smoke), Dependency Review -
pass; CodeQL is an external limitation due to Kotlin 2.5.0 (github/codeql#23167).
## Limits of automatic checks
Physical devices/OEM, QR camera, real Wi-Fi/hotspot, TalkBack and
full manual matrix U/C/P/M/N/L were not performed: by the owner’s decision dated
12/16/2026, manual checks were excluded from release gate 2.4.0. The corresponding
areas are covered with automatic tests/instrumentation/smoke to the extent described in `docs/reviews/2026-12-15-full-plan-audit.md`.
