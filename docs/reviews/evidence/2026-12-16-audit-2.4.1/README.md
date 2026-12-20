# Audits of candidate 2.4.1 - 12/16/2026
Candidate `2.4.1` (`versionCode 37`) prepared after audit 2.4.0; The tag
`v2.4.0` and the published Release were not changed. Candidate not published.
- JVM/Robolectric: **513** tests, 0 failures/errors/skipped.
- JaCoCo: **27.70%** line coverage (CI gate raised to 27%).
- Python tools: **16/16**; `check_locales.py` - parity, placeholders and
absence of hard-coded Russian UI lines.
- lintDebug, ktlintCheck, detekt - successful.
- `assembleDebug`, `assembleRelease`, `bundleRelease` - successful,
production-certificate CN=TrainChat,
SHA-256 `57924ea72ad0e2a935d0d7928acc9275f1c3e767f8c0600db5e0418ff1cb7d9d`.
- `verify-release-apk.sh`: 2.4.1 / 37, minSdk 31, v3, not debuggable, not
profileable, allowBackup=false, 16 permissions without `WAKE_LOCK`.
- `jarsigner -verify` AAB — exit 0; `bundletool validate` — exit 0.
- APK SHA-256
`7e714878fcdae4484f45699599c748c01f597bff235842fb7afe0983ebfb9791`
(6,855,851 bytes).
- AAB SHA-256
`b3b735fb2760fde233247655ef9841a31796c63e176b9fe1839bcf4f6fe76726`
(9,114,639 bytes).
Instrumentation API 31/36 and hosted CI run on PR; CodeQL remains
an external limitation due to Kotlin 2.5.0. Audit details are in
[`2026-12-16-post-release-audit.md`](../../2026-12-16-post-release-audit.md).
