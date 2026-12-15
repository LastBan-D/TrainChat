# Проверки кандидата 2.4.1 — 16.12.2026

Кандидат `2.4.1` (`versionCode 37`) подготовлен после аудита 2.4.0; тег
`v2.4.0` и опубликованный Release не изменялись. Кандидат не опубликован.

- JVM/Robolectric: **513** тестов, 0 failures/errors/skipped.
- JaCoCo: **27,70%** line coverage (CI gate поднят до 27%).
- Python tools: **16/16**; `check_locales.py` — parity, placeholders и
  отсутствие захардкоженных русских UI-строк.
- lintDebug, ktlintCheck, detekt — успешно.
- `assembleDebug`, `assembleRelease`, `bundleRelease` — успешно,
  production-сертификат CN=TrainChat,
  SHA-256 `57924ea72ad0e2a935d0d7928acc9275f1c3e767f8c0600db5e0418ff1cb7d9d`.
- `verify-release-apk.sh`: 2.4.1 / 37, minSdk 31, v3, не debuggable, не
  profileable, allowBackup=false, 16 permissions без `WAKE_LOCK`.
- `jarsigner -verify` AAB — exit 0; `bundletool validate` — exit 0.
- APK SHA-256
  `7e714878fcdae4484f45699599c748c01f597bff235842fb7afe0983ebfb9791`
  (6 855 851 bytes).
- AAB SHA-256
  `b3b735fb2760fde233247655ef9841a31796c63e176b9fe1839bcf4f6fe76726`
  (9 114 639 bytes).

Instrumentation API 31/36 и hosted CI выполняются на PR; CodeQL остаётся
внешним ограничением из-за Kotlin 2.5.0. Подробности аудита — в
[`2026-12-16-post-release-audit.md`](../../2026-12-16-post-release-audit.md).
