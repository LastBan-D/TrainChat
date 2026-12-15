# Релиз TrainChat 2.4.0 — 16.12.2026

- Merge PR #6: `master` = `e0f7b676372311be53feb57d53056a632c7b01e5`.
- Тег: `v2.4.0` на `e0f7b67`.
- GitHub Release: https://github.com/LastBan-D/TrainChat/releases/tag/v2.4.0
  (Latest, вложение `TrainChat-2.4.0-release.apk`).
- APK из `master`: SHA-256
  `c07f8a9c0a11b0a43c365c35cc9d561fd456a7d565aae3e00b1eabb8e3daa0ce`,
  6 842 259 bytes.
- AAB из `master`: SHA-256
  `23030ab761186471bb5b2d20251083be68027b1065477e51eebc597ab7f75d7d`,
  9 112 067 bytes.
- Сертификат: CN=TrainChat, SHA-256
  `57924ea72ad0e2a935d0d7928acc9275f1c3e767f8c0600db5e0418ff1cb7d9d`.

## Проверки релизного APK

- `verify-release-apk.sh`: `dev.trainchat`, 2.4.0 / 36, minSdk 31, v3,
  CN=TrainChat, сертификат совпал, 16 permissions, без `WAKE_LOCK`.
- `jarsigner -verify` AAB — exit 0; `bundletool validate` — успешно;
  manifest `dev.trainchat` / 2.4.0 / 36.
- `curl` скачал published asset из GitHub Release: SHA-256 совпал
  (`c07f8a9c…`), размер 6 842 259 bytes; asset SHA-256 на странице Release
  совпал.
- На обоих AVD (`TrainChat_API31`, `TrainChat_API36b`): чистая установка
  `TrainChat-2.3.3-release.apk` → `adb install -r` published APK → запуск
  `Status: ok` (API 31 — 1288 ms, API 36 — 583 ms), `versionCode=36`,
  `versionName=2.4.0`; process-death smoke пройден.
- Hosted CI на PR #6 (`0bce440`): `CI` — Success (build, instrumentation 31/36
  с `generateBaselineProfile`, benchmark и release smoke), Dependency Review —
  pass; CodeQL — внешнее ограничение из-за Kotlin 2.5.0 (github/codeql#23167).

## Границы автоматических проверок

Физические устройства/OEM, QR-камера, реальный Wi-Fi/hotspot, TalkBack и
полная ручная матрица U/C/P/M/N/L не выполнялись: решением владельца от
16.12.2026 ручные проверки исключены из релизного gate 2.4.0. Соответствующие
области покрыты автоматическими тестами/instrumentation/smoke в объёме,
описанном в `docs/reviews/2026-12-15-full-plan-audit.md`.
