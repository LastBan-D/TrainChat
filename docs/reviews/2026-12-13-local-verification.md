# Local review 12/13/2026
Applies to G3 (transfers and tests) and D1–D5 (documentation). Base:
`707d3b79324976c2086f8aab2273cbc74e3c4793` plus uncommitted
diff of the working tree. Public `master` at the time of verification - `2b0ef4c`.
## Build and tests
| Check | Result |
|---|---|
| `:app:testDebugUnitTest` | 417 tests, 0 failures, 0 errors, 0 skipped |
| `:app:connectedDebugAndroidTest` | API 31: 8/8; API 36: 8/8; `libraryToolbarOpensSystemDocumentPicker` is in both branches |
| `:app:lintDebug` | successful, 0 errors |
| `:app:ktlintCheck` | successful |
| `:app:detekt` | successful |
| `:app:assembleDebug` | successful, SHA-256 APK `a563c6d0c8e4bd398ed97250aaefe4dbc06a6b2ca87daae16321e150ec57fac5` |
Instrumented tests were run on `TrainChat_API31` (Android 12)
and `TrainChat_API36` (Android 16), both emulators. Physical phones
did not participate.
## File sizes

Counting method: physical lines `*.kt` from `app/src/main/java`, including
empty lines and comments; Python script calculates
`len(text.splitlines())`. There are only 112 files, files with more than 700 lines - 0.
| File | Line |
|---|---:|
| `connect/ConnectionManager.kt` | 694 |
| `chat/ChatRepository.kt` | 654 |
| `chat/SwitchableTransport.kt` | 519 |
| `chat/HistoryPersistence.kt` | 482 |
| `ui/screens/LibraryScreen.kt` | 465 |
| `data/RoomHistoryRepository.kt` | 453 |
| `ui/screens/ChatScreen.kt` | 445 |
| `ui/screens/RoomsScreen.kt` | 402 |
## Links and documents
Local links and anchors in README, CONTRIBUTING, RELEASE, PLAN, SETUP,
SECURITY, `docs/github-about.md` and `docs/releases/*.md` checked by
script: no broken ones. `git diff --check` - no errors (only
Git warnings about LF/CRLF normalization).
Changed files D1–D3, D5: `README.md`, `CONTRIBUTING.md`, `RELEASE.md`,
`PLAN.md`, `.github/ISSUE_TEMPLATE/feature_request.md`,
`docs/github-about.md`, `docs/releases/2.4.0.md`,
`docs/reviews/2026-12-13-local-verification.md`,
`docs/reviews/2026-12-13-test-hygiene.md`,
`docs/reviews/playback-2026-12-13-local/README.md`.
`PLAN-NEXT.md` was removed: it was replaced by a single `PLAN.md`.
## GitHub
Public page: About contains “TrainChat - local collaborative
watching movies over Wi-Fi”, there is no link to Releases in About. Link
`/releases/latest` opens `v2.3.3`; The APK is available in the release. Ready-made
About values are saved in [docs/github-about.md](../github-about.md);
cannot be applied without access to the Settings of the repository.
Public `master` contains `PLAN-2026-12-13.md`, `PLAN-2026-12-14.md` and
`PLAN-DEEPSEEK.md`, which are not in the local tree; The README at `master`
refers to a deprecated plan. The local README has already been translated to
`PLAN.md`. Updating a public page requires PR and access to GitHub.
