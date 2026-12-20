# TrainChat - post-release audit 2.4.0 and preparation 2.4.1
**Date:** 12/16/2026
**Base:** `master` = `e2162baf069fd69a85dca200d954ad483b2db0e9`
(tag `v2.4.0` = `e0f7b676372311be53feb57d53056a632c7b01e5` did not change).
**Area:**code, security, build/CI, tests, documentation, repository and
temporary files. Audit performed after 2.4.0 was published; fixes are released
as a separate PR as **2.4.1 (`versionCode 37`)**.
## Summary
- No critical findings.
- High: **H1** fixed - host key pinning was lost when reconnecting from
"Recent Rooms" (there was no `hostSigningKey` in `RoomHistoryEntry`). Now the key
is stored in the history record and payload, and the confirmed v5 key additionally
is fixed in `SettingsStore` as a fallback for old records 2.4.0.
Added unit and integration tests (including reconnection with the old
payload without a key).
- Medium: **M1** fixed - `RoomParticipants` could arrive to the guest earlier
`Welcome` and discarded. The host publishes the composition after `Welcome`, the guest
buffers the early `RoomParticipants` before `Welcome`; added tests for both
mechanisms.
- Low:
- **L1** — `SecureChannel.send` re-checks `state` and the key under
`sendMutex`, test “send after close”;
- **L2** — `DiagnosticsLog` masks IPv6 (including IPv4-mapped), test;
- **L3** - release no longer `profileable`, test added to
`verify-release-apk.sh`;
- **L4** - system chat events, notifications, channels, foreground service,
the player stop button and connection errors have been transferred to RU/EN resources;
`tools/check_locales.py` now catches hard-coded Russian UI strings,
Python tests 16/16;
- **L5** - added `baselineprofile/gradle.lockfile`; `verify-tag.yml`
checks the production certificate of the published APK on
`release: published`; a warning about drift
`baseline-prof.txt` has been added to CI (the profile depends on the emulator environment, so it doesn’t crash
job); the coverage threshold was raised from 25% to 27% (actual 27.70%);
CodeQL remains an external limitation due to Kotlin 2.5.0
(github/codeql#23167);
- **L6** - the first creation/download of a Keystore key from the host is moved to
`Dispatchers.IO`.
## Documentation
- `RELEASE.md` has been rewritten to match the actual state: 2.4.0 published,
tag/Release are immutable, the manual matrix is excluded from the gate by the owner’s decision,
2.4.1 - next candidate.
- `docs/reviews/2026-12-15-full-plan-audit.md`: added a banner about the historical
status of the main part; current status is in the publication sections.
- Fixed broken anchors/links in `README.md`, `RELEASE.md`, `CONTRIBUTING.md`,
`docs/reviews/2026-12-14-local-regression.md`.
- `CONTRIBUTING.md`: four workflows (added `verify-tag.yml`).
- `CHANGELOG.md`: date 2.4.0 corrected to 12/16/2026, CodeQL line clarified,
candidate section added 2.4.1.
- `SECURITY.md`: synchronized with the actual pre-auth limiter.
- `docs/reviews/2026-12-15-stage5-audit.md`: corrected wording about logs
(they are local and excluded `.gitignore`); coverage threshold clarified.
- `docs/releases/2.4.0.md`: clarified that AAB is included in the local archive.
## Cleaning
- Removed from `dist/`: 4 old candidate-zip, APK 2.3.2, logs/notes of old
candidates, temporary `av.py`/`pair.py`, empty logs. Final ones saved
`TrainChat-2.4.0-release.apk`, `TrainChat-2.4.0-release-archive.zip`,
`TrainChat-2.3.3-release.apk`, `v2.4.0-release.md`.
- Deleted `docs/TrainChat-2.3.3-release.apk` (duplicate), `tools/__pycache__`,
86 local `.log` to `docs/reviews`, build caches (`app/build`,
`baselineprofile/build`, `build`, `.gradle`, `.kotlin`).
- Tracked-evidence: removed 3 generated coverage XML (~4.8 MB), 8
binary Gradle outputs (`*.pb`, `*.bin`), 19 duplicate runs
`run2…run20`; heavy PNG screenshot is compressed; links/README updated.
Git history has not been rewritten - the `v2.4.0` tag and past commits are unchanged.
- Removed temporary worktrees (`tc-parent`, `trainchat-base`,
`.codex/.../unify-project-plan`), old local branches (backup of unique
branches - `~/Documents/TrainChat-old-branches-2.4.1.bundle`), completely cleared the contents of `C:\Temp\opencode` (1.24 GB → 0).
- Backup of candidate notes and old copy `HistoryRecoveryTest.kt` —
`~/Documents/TrainChat-2.4.1-cleanup-backup.zip`.
## Checks 2.4.1
| Check | Result |
|---|---|
| JVM/Robolectric | 513 tests, 0 failures/errors/skipped |
| JaCoCo | 27.70% line coverage (CI gate 27%) |
| Python tools | 16/16; locale parity and prohibition of hardcoded UI strings |
| lint/ktlint/detekt | successful |
| `assembleDebug`, `assembleRelease`, `bundleRelease` | successfully; release is signed with a production certificate |
| `verify-release-apk.sh` (2.4.1/37) | successful: v3, CN=TrainChat, SHA-256 certificate matched, not debuggable, not profileable, allowBackup=false, 16 permissions without `WAKE_LOCK` |
| `jarsigner -verify` AAB | exit 0 |
| `bundletool validate` AAB | exit 0 |
| Instrumentation on AVD API 31/36 | running hosted CI on PR (emulators were not launched locally in this session) |
| Hosted CI | the result is recorded on PR; CodeQL - external limitation of Kotlin 2.5.0 |
Artifacts 2.4.1 from the tested assembly (not published, no tag set):
- APK: SHA-256 `7e714878fcdae4484f45699599c748c01f597bff235842fb7afe0983ebfb9791`,
6,855,851 bytes;
- AAB: SHA-256 `b3b735fb2760fde233247655ef9841a31796c63e176b9fe1839bcf4f6fe76726`,
9 114 639 bytes.
## Restrictions
- 2.4.1 not published; `v2.4.0` remains the latest GitHub Release until
separate gate pass.
- Physical/OEM devices, real Wi-Fi/hotspot, QR camera, TalkBack and
full manual matrix have not been tested; these are the documented limits of
automatic acceptance.
- CodeQL does not parse Kotlin 2.5.0 (external blocker).
