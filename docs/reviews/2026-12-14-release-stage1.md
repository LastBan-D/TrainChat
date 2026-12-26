# Stage 1. Initial state and signature - 12/14/2026
Check performed on the working tree `C:\Dev\TrainChat`, Windows, JBR 25.0.4.1.
Passwords and storage files are not included in the report. Local attempt logs:
`C:\Temp\tc-release-240\stage1\2026-12-14-01`.
## Initial state
| Parameter | Value |
|---|---|
| Branch | `plan/2.4-stage2` |
| HEAD | `db4d650986d1c209e8210b615da7c5499506a9c3` |
| Upstream by local tracking ref | `origin/plan/2.4-stage2`, no discrepancies (fetch was not executed) |
| `git diff --check` | no errors |
| Connected emulators | `emulator-5554`, `emulator-5556` |
Uncommitted changes at the time of snapshot (before adding this report): 9 files, +236/−612.
| File | Contents |
|---|---|
| `app/src/main/java/dev/trainchat/ui/player/PlayerTopBar.kt` | parameter `mediaMismatch`; when connecting and different files, “Miscellaneous files” is shown instead of the synchronization status |
| `app/src/main/java/dev/trainchat/ui/screens/PlayerScreen.kt` | transfer `mediaMismatch` to the top panel |
| `app/src/main/res/values/strings.xml` | line `player_sync_media_mismatch` |
| `app/src/test/java/dev/trainchat/connect/ConnectionManagerTest.kt` | the test of the first signed replica after `Welcome` carries `switchRoom` before connecting; old attempt late completion test additionally checks observer, sync and chat |
| `PLAN.md` | plan replaced with final scenario for release 2.4.0 |
| `README.md`, `docs/releases/2.4.0.md` | the physical matrix has been replaced by acceptance on emulators |
| `RELEASE.md` | the “Two devices” section has been replaced with “Two emulators” |
| `docs/github-about.md` | state of the repository card after PR #4 |
Edits reviewed before inclusion in the work: player changes show actual
differences in files, tests cover the first signed replica and late completion of the
old attempt, documentation is provided to the emulator stand.
## Control APK 2.3.3
| Parameter | Value |
|---|---|
| Path | `dist/TrainChat-2.3.3-release.apk` |
| Size | 8,299,511 bytes |
| SHA-256 | `D577A6BA28AEDBE1EE4AE98A9ECCC3E516AAF2E647D1130BF84F4369711BAB84` |
| Waiting for the plan | `d577a6ba28aedbe1ee4ae98a9eccc3e516aaf2e647d1130bf84f4369711bab84` |
| Result | matches |
## Signature
- `keystore.properties` is restored to root from an external backup and remains
outside of git (`keystore.properties` and `*.jks` in `.gitignore`).
- JKS in the working tree, byte byte matches the backup copy.
- `keytool -list -v -alias trainchat`: `PrivateKeyEntry`.
- SHA-256 certificate from `keytool`: `57924EA72AD0E2A935D0D7928ACC9275F1C3E767F8C0600DB5E0418FF1CB7D9D`.
- `apksigner verify --print-certs` for 2.3.3: that same fingerprint, signature v3.
- `gradlew :app:signingReport`: release option uses `trainchat-release.jks`, alias `trainchat`, certificate SHA-256 matches.
- Private key verification via `keytool -certreq`: code 0; temporary CSR deleted.
## Stage result

- [x] The base SHA and the composition of local changes were recorded.
- [x] SHA-256 of the control APK 2.3.3 coincided with the expected one.
- [x] Access to the previous key was confirmed, the certificate fingerprint matches the APK.
Stage 1 is completed. The next step is preparing the emulator stand (stage 2).
