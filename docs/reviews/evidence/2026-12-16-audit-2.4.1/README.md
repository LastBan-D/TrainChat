# Проверки кандидата 2.4.1 — 16.12.2026

Релиз `2.4.1` (`versionCode 37`) опубликован 16.12.2026: тег `v2.4.1` на
`6aa610a4059c8bb5866b94ab2dd2dd6e214d2953` (merge PR #8), GitHub Release
https://github.com/LastBan-D/TrainChat/releases/tag/v2.4.1. Тег `v2.4.0` и
его Release не изменялись.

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
  `4fb6ca9c5260cf90efef0e60be66915568533babaae506ad2e6c74b9c2477008`
  (6 855 851 bytes).
- AAB SHA-256
  `e69e9ddfe0766cce05e410e3aeb74e13a5b542c329c3648451051c1db3d39f63`
  (9 114 636 bytes).
- Hosted CI: PR #8 (`81c38f2`) и `master` (`6aa610a`, CI #43) — **Success**
  (build + instrumentation 31/36 + baseline profile/benchmark/release smoke).
- `Verify release tag`: tag-push `v2.4.1` (#2) и `release: published` (#3,
  production-сертификат опубликованного APK) — **Success**.
- Скачанный из GitHub Release APK совпал по SHA-256 и прошёл
  `verify-release-apk.sh`; установлен поверх 2.3.3 на обоих AVD API 31/36
  (`versionCode=37`, `versionName=2.4.1`, `Status: ok`), process-death smoke
  пройден. CodeQL остаётся внешним ограничением из-за Kotlin 2.5.0.
  Подробности аудита — в
  [`2026-12-16-post-release-audit.md`](../../2026-12-16-post-release-audit.md).
