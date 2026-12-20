# Candidate 2.4.1 verification — 2026-12-16

TrainChat 2.4.1 (`versionCode 37`) was published on 2026-12-16. Tag `v2.4.1` points to `6aa610a4059c8bb5866b94ab2dd2dd6e214d2953` (merge of PR #8). The [GitHub Release](https://github.com/LastBan-D/TrainChat/releases/tag/v2.4.1) is published. The `v2.4.0` tag and Release were not changed.

- JVM/Robolectric: **513** tests; 0 failures, errors, or skips.
- JaCoCo: **27.70%** line coverage (CI gate 27%).
- Python tools: **16/16**; locale parity, placeholders, and no hard-coded Russian UI strings.
- `lintDebug`, `ktlintCheck`, `detekt`: passed.
- `assembleDebug`, `assembleRelease`, `bundleRelease`: passed. Production certificate CN=TrainChat, SHA-256 `57924ea72ad0e2a935d0d7928acc9275f1c3e767f8c0600db5e0418ff1cb7d9d`.
- `verify-release-apk.sh`: 2.4.1/37, minSdk 31, v3, not debuggable/profileable, `allowBackup=false`, 16 permissions without `WAKE_LOCK`.
- APK SHA-256 `4fb6ca9c5260cf90efef0e60be66915568533babaae506ad2e6c74b9c2477008` (6,855,851 bytes); AAB SHA-256 `e69e9ddfe0766cce05e410e3aeb74e13a5b542c329c3648451051c1db3d39f63` (9,114,636 bytes).
- Hosted CI: PR #8 (`81c38f2`) and `master` (`6aa610a`, run #43) succeeded, including instrumentation API 31/36. Verify release tag jobs #2 and #3 passed.
- The downloaded release APK matched its recorded SHA-256 and passed verification; upgrade install over 2.3.3 and process-death smoke passed on API 31/36 AVDs.
- CodeQL remains externally blocked by Kotlin 2.5.0. See the [post-release audit](../../2026-12-16-post-release-audit.md).
