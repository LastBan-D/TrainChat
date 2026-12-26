# TrainChat 2.4.0 - full audit of the plan
> **Historical document.** The main part below up to the section “Addition from
> 12/16/2026” - cut to 12/15–16/2026 before the owner’s decision on autonomous
> acceptance and before publication; the phrases “stage not closed”, “R6-05/R6-06 not completed”, “publication blocked” refer to that moment. post-release fixes are for 2.4.1.
**Audit date:** 12/15/2026
**Scope:** all points R0-01...R6-06 and decisions on stage 7 proposals.
**Branch/initial HEAD at start of review:** `plan/2.4-acceptance`, `92c37a18356a3138778dbaa859d39bedfdd8f05a`. At this point, the working tree already contained uncommitted changes from stages 4–5; they are saved and verified. Later, a local candidate `e5eaeaa` was published, but the retention follow-up removed automatic limits, so its APK/AAB is superseded and not suitable for release.
**Decision at the time of the audit:** local automatic gates of follow-up changes pass, but stage 6 and publication are not closed. Before a clean SHA after retention changes, a full manual matrix on the APK of this SHA and a hosted CI tag/Release are prohibited.
## Summary of checks for the current tree
| Check | Result | Limitation/artifact |
|---|---|---|
| JVM unit/Robolectric | 505 tests, 0 failures, 0 errors, 0 skipped | `app/build/test-results/testDebugUnitTest/` (local follow-up run) |
| Instrumentation | API 31: 16/16; API 36: 16/16; no errors or omissions | Two AVDs `TrainChat_API31` and `TrainChat_API36b`; `app/build/outputs/androidTest-results/connected/debug/` |
| Python | 14/14 | `python -m unittest discover -s tools` |
| Local parity | keys, plural forms and placeholders are the same | `python tools/check_locales.py` |
| JaCoCo | 27.61% line coverage, gate 25% passed | `app/build/reports/coverage/test/debug/report.xml` (local follow-up run) |
| Lint/ktlint/detekt | successfully; lint without errors | `app/build/reports/lint-results-debug.html`; remain Android compatibility warnings/hints |
| Process-death smoke | API 31 and API 36 passed | `python tools/process_death_smoke.py`, debug package |
| Baseline Profile | re-generated after retention changes to API 36 AVD; 15,851 rules, 1,643,192 bytes; API36 benchmark passed | `app/src/release/generated/baselineProfiles/baseline-prof.txt`; `coldStartup` profile-generation runner is skipped, startup profile rules are not generated |
| APK packaging | signed release APK verified, 2.4.0/36, minSdk 31, 16 permissions, `WAKE_LOCK` missing | Preliminary artifact from uncommitted tree, non-publication candidate: SHA-256 `fe582fd8e81c0a53479181083d65836b5d355f548a2f1591a1a0d6392d6648b9`; verifier confirmed v3 and production cert SHA-256 `57924ea72ad0e2a935d0d7928acc9275f1c3e767f8c0600db5e0418ff1cb7d9d` |
| AAB | Gradle compiled AAB; `jarsigner -verify` output `jar verified`; package/version verified by APK | Preliminary AAB SHA-256 `9b2d07346e6e4460be4787b35112d1894c918969135e7e473cb4d0d5c49dda55`, 9,109,302 bytes. We need a repeat from the clean final SHA and a separate check of the bundle manifest |
| Real GitHub Manual Review | the Settings button sent a request; UI showed the latest published version 2.3.3 | Tested one explicit check for API 36, not background network monitoring |
| Release smoke | Clean APK e5eaeaa cold installed and running on API 31/36; separately checked install update over 2.3.3 on d089018 | [`release-candidate-e5eaeaa.txt`](evidence/2026-12-15-full-plan/release-candidate-e5eaeaa.txt). Saving created messages/photos/reactions is not confirmed |

The first lint attempt found formatting violations in the added Android test and new Detekt findings in the affected code; they are fixed. The restart of `lintDebug`, `ktlintCheck`, `detekt` was completed. The `jarsigner` diagnostic output for AAB also has the standard warning about the self-signed certificate and reading ZIP entries via `JarInputStream`; the signature was confirmed by `jar verified`, the fingerprint matched the expected production certificate. Artifacts from the uncommitted tree are provided for tracing purposes only and cannot be published.
## Clean local candidate and additional observations
After the first audit, the sources were committed with a clean commit `d0890181d3ccae5d7b97a981c41db328c02e2b68`. APK/AAB from this commit have been rebuilt; this is the last clean candidate before fixing the rate-limit error display:
| Artifact | SHA-256 | Size | Check |
|---|---|---:|---|
| APK | `b291221c3059ed9e3262ec3e70b82c7577c4f0548ebc6c32f796e3087e404dba` | 6,824,691 bytes | `verify-release-apk.sh`: 2.4.0/36, v3, expected CN/fingerprint, minSdk 31, 16 permissions, no `WAKE_LOCK`; `aapt dump badging`: `dev.trainchat` |
| AAB | `c01293b082a2d68394d6b979267704a32d00c734f320a9c380a3d6eefcb2f37c` | 9,108,441 bytes | `jarsigner -verify` → `jar verified`; `bundletool validate`; `bundletool dump manifest`: `dev.trainchat`, version 2.4.0 / 36; the certificate matches the APK |
The last candidate before the follow-up by retention is assembled from pure SHA `e5eaeaa4109e017b62c51abc9a640d8d21e0abe4`:
| Artifact | SHA-256 | Size | Check |
|---|---|---:|---|
| APK | `c49ab423cc5a997d985a74d826082034e6d79ea3abc8919910d7519671727f71` | 6,825,895 bytes | verifier passed: `dev.trainchat`, 2.4.0/36, v3, cert SHA matches, minSdk 31, 16 permissions, no `WAKE_LOCK` |
| AAB | `1b5460db4f755d6ab4e26a9e6cd1afe913f705db1bfdef324f6c950098018cea` | 9,109,430 bytes | `jarsigner -verify`, `bundletool validate`, manifest `dev.trainchat` / 2.4.0 / 36 passed; cert SHA matches |

The rebuild report and actually untested scripts are collected in [`release-candidate-e5eaeaa.txt`](evidence/2026-12-15-full-plan/release-candidate-e5eaeaa.txt), the response from the manual version check is in [`github-check-e5eaeaa.txt`](evidence/2026-12-15-full-plan/github-check-e5eaeaa.txt), UI snapshot: ![GitHub rate-limit status on API 36](evidence/2026-12-15-full-plan/api36-settings-github-rate-limit.png). This APK/AAB superseded after removing history restrictions.
On both AVDs, the `adb install -r` team installed this signed APK on top of `TrainChat 2.3.3` (versionCode 35), then the cold start ended with `Status: ok` (API31: 956 ms, API36: 1496 ms). An empty host room was created on API31 before the update; After the update, the Rooms tab showed it as recent room. This **does not confirm** the saving of previously created posts/photos/reactions: there was no such user story in this pair. API36 host/guest connection did not complete, so network scripts remain untested on this candidate.

When pressing the manual button, the GitHub API first returned the latest published 2.3.3 on the previous local APK, and later responded with an HTTP 403 `rate limit exceeded`. Android connectivity and DNS were available. In `d089018` this was displayed as an internet connection error; the correction to GitHub rate-limit classification as temporary unavailability was made after this commit and still requires a clean rebuild. Until a successful request on a new candidate, the manual review is not considered passed.
## Stages 0-5: audit for each ID
Stages 0-5 are assessed against `PLAN.md` criteria and specialized reports. Later reports and results on the current tree take precedence over the original snapshots. Stage 0 builds on the 12/14 completion report, which complements its historical audit. Items with marked restrictions are not treated as an unconditional check on physical devices.
| ID | Status by criterion | Code/proof | Limitation and relevance |
|---|---|---|---|
| R0-01 | Closed due to audit | key/config is moved outside the repo; `docs/reviews/2026-12-14-stage0-completion.md` | The secret values ​​were not read in this run; Before publishing, repeat the ACL/key availability. |
| R0-02 | Closed | U/C/P/M/N/L matrix is ​​contained in `PLAN.md`, stage 3 has a detailed scenario report | Stage 3 historical APKs are out of date for 2.4.0 final. |
| R0-03 | Closed at stage 0 | `PlaybackService`, MediaSession, foreground playback; stage0 completion; follow-up check R3/R5 | The current build requires a release repeat of the full background matrix. |
| R0-04 | Closed at stage 0 | `BackgroundPauseController`, policy tests; stage0 completion / unit suite | Long-term OEM background restrictions have not been tested. |
| R0-05 | Closed by AVD/test evidence | `SessionRestorePolicy`, `rememberSaveable`, process-death; stage0 completion, stage5 audit, current debug smoke 31/36 | Current check debug; the final release smoke comes in R6. |
| R0-06 | Closed due to protocol/cryptography tests | Signed ack/playback, photo credit, channel binding, host key pinning; stage0 completion | Cross-network scenarios are limited to two AVDs; independent cross-process harness is not supplied (see R5-02). |
| R0-07 | Closed on implementation and local CI path | pinned actions, JDK 21, release verifier; `.github/workflows/ci.yml`, `.github/scripts/verify-release-apk.sh` | Hosted workflow and CodeQL were not run in this task. |
| R1-01 | Closed | `ChatRepositoryTest`, `ChatSigningTest`, `VirtualPhonesIntegrationTest`; `2026-12-15-stage1-audit.md` | Changes in stages 4–6 require verification on the final release APK. |
| R1-02 | Closed | notifications/FGS, permission notification, manifest and session-action tests; stage1 audit | Not tested on real OEM Android. |
| R1-03 | Closed | `WifiPermissionsTest`, `MediaPermissionsTest`, instrumentation on API 31/36; stage1 audit | Reproducibility depends on the system permission dialog; there is no physical device. |
| R1-04 | Closed | `WifiRetryPolicyTest`, `ConnectionManagerTest`, `VirtualPhonesIntegrationTest`; stage1 audit | Wi-Fi/cellular switching and WPA3 have not been tested on phones. |
| R1-05 | Closed on implementation/socket tests | `TcpServerTest` checks for bind and unreachable address; stage1 audit | OEM interface naming/real network interfaces require device acceptance. |
| R1-06 | Closed with restrictions | `PlaybackControllerReleaseTest`; P-01 manually on API 36, evidence in stage1 audit | Manual dock/chat Back-flow on two physical devices has not been tested. |
| R1-07 | Closed | atomic write/recovery, schema migration, encrypted token tests; stage1 audit | The current per-room migration is additionally tested in R6 instrumentation. |
| R1-08 | Closed for initial release; policy 2.4.0 expanded | payload/image/order/author tests limits; stage1 audit; R6 retention tests | Stage 1 has historically limited the active list to 200 posts/10 photos. In 2.4.0 this eviction is removed: all rooms, messages and photos are stored until explicitly cleared; There are still restrictions on the free space and memory capacity of the device. |
| R1-09 | Closed due to tests and UI tree | `FLAG_SECURE`, clipboard, redaction, QR/URI checks; stage1 audit | Does not replace the separate TalkBack run R4-01. |
| R2-01 | Closed | state-holder/component tests; `2026-12-15-stage2-audit.md` | UI composition coverage - Robolectric/AVD. |
| R2-02 | Closed | router/verifier/roster, peer queues and partial delivery; stage2 unit/stress tests | Three-peer stress does not extend the user's release limit; multi-peer extension is deferred. |
| R2-03 | Closed | architectural Python guards, ports, enums and connection policies; stage2 audit | The criterion is confirmed by automatic guards, not by a separate architectural review of a third-party team. |
| R2-04 | Closed under StrictMode | I/O is assigned to IO; instrumented StrictMode API 31/36; stage2 audit | AVD frame-overrun high; absence of physical jank is not asserted. |
| R2-05 | Closed due to local builds/CI configuration | JDK 21, pinned actions, JaCoCo, Baseline Profile, macrobenchmark; stage2 audit | Hosted CI failed on the current SHA. Baseline Profile regenerated locally on API 36. |
| R2-06 | Closed | old/current/future golden schemas; migration instrumented tests; stage2 audit | Installed fixtures do not cover OEM-specific storage failures. |
| R3-01 | Closed on the previous release APK | Full matrix U/C/P/M/N/L; `2026-12-15-stage3-audit.md` | This APK SHA `44b036…` has been deprecated since the changes in steps 4-6. The matrix must be repeated on the final SHA. |
| R3-02 | Closed on the same APK | Two AVD API 31/36, shared network/hotspot, text/photo/seek/reconnect; stage3 audit | Does not prove to work on physical network chips. |
| R3-03 | Closed on the same APK | Media controls, lock screen, quick reply; stage3 audit | The final APK must repeat release acceptance. |
| R3-04 | Closed as before and current debug smoke | kill on Chat/Player/Join in stage3; process-death script API31/36 | The current release matrix has not yet been completely repeated. |
| R3-05 | Closed on the same APK | partial media access/revoke/retry on API36; stage3 audit | It is required to repeat the affected scenario on the final release if necessary. |
| R4-01 | Closed with manual restriction | `AccessibilityContrastTest`, semantics/UI tree; `2026-12-15-stage4-audit.md` | Manual TalkBack and Accessibility Scanner failed; Scanner is missing from AVD. |
| R4-02 | Closed | destructive confirmations, search reset, single-top, in-flight guard; stage4 audit | AVD checks; not external usability review. |
| R4-03 | Closed for resources/automation and screen scripts | resources/plurals, 200% font, landscape/tablet, evidence stage4 | The completeness of the Russian/English language for 2.4.0 is additionally closed with locale parity and locale tests; human copy edit is not a machine gate. |
| R4-04 | Closed with limited ratings | cold-start benchmark and Baseline Profile; stage4 audit | High frame-overrun emulator; hardware jank/leak profiler is not tested. |
| R4-05 | Closed | Diagnostics redaction, encrypted install token, private channels; stage4 audit | No telemetry in checked dependency/source inventory; user manual export of logs remains possible. |
| R5-01 | Closed due to automated tests | notifications/service/player/photo/process death; stage5 audit and current 502 JVM tests | Automatic gates are locally repeated on `e5eaeaa`; hosted workflow has not yet completed. |
| R5-02 | Closed with restrictions | manual host/guest script stage3 and `VirtualPhonesIntegrationTest`; stage5 audit | There is no separate automated harness with two independent Android processes; hosted CI has not launched yet. |
| R5-03 | Closed with restrictions | process death/rotation/API31/36; stage5 audit and current debug process smoke | TalkBack/Scanner restrictions are retained from R4-01. |
| R5-04 | Closed due to local configuration | workflow includes Python, coverage, lint, release verify, API31/36 instrumentation and smoke | GitHub Actions workflow must be executed on PR for release SHA; this is blocking publication for now. |
## Stage 6 and agreed volume of stage 7
| ID/offer | Status | Confirmation | Blocker/Border |
|---|---|---|---|
| R6-01 Documentation | At work; core files are synchronized by this change | README, CHANGELOG, `docs/releases/2.4.0.md`, PLAN, RELEASE | The final publication status, SHA and published link can only be added after the gate. |
| R6-02 Room history | Implemented; full retention without automatic eviction added in this follow-up | `MessageStore.kt`, `MessageStoreTest`, `MultiRoomHistoryTest`, `HistoryPersistence`; separate encrypted file per room, lazy migration if roomId matches, all rooms/messages/photos before explicit clearing | Requires full re-CI and acceptance on new SHA; Unlimited local capacity depends on available space and device memory. |
| R6-02 RU/EN | Implemented; resource parity and locale tests | `values/strings.xml`, `values-en/strings.xml`, `locales_config.xml`, `LocaleResourcesTest`, `tools/check_locales.py` | Automatic check closes resources/placeholders; manual linguistic review remains a limitation. |
| R6-02 diagnostics/version | Local logs; the request is launched only by the Settings button; telemetry inventory is empty; rate-limit is now classified correctly | `DiagnosticsLog`, `GithubReleaseCheckerTest`; e5eaeaa API36 showed the correct message with 403 | A successful API response to e5eaeaa was not received due to GitHub HTTP 403 rate limit; Availability when the restriction is removed is not re-checked. |
| R6-02 Baseline Profile | Locally generated on `TrainChat_API36b` | `app/src/release/generated/baselineProfiles/baseline-prof.txt`, 15,851 rules | `startup profile` is not generated by the current macro tests; AndroidX runner skips coldStartup with profile generation. |
| R6-02 AAB/Data Safety | AAB production - signed locally; Data Safety draft created | `docs/privacy/data-safety-2.4.0.md`, preliminary bundle build | Requires repeating a clean build and checking the final dependency/data flow; There is no sending to Play and there will not be without a separate solution. |
| Multi-peer 3+ | Deferred by user decision | PLAN §10: current behavior and limit retained | Expansion/separate acceptance of 3+ devices is not included in 2.4.0. |
| R6-03 Final Candidate | APK/AAB from `e5eaeaa` superseded; production rebuild waits for a clean commit after retention changes | The new local APK will need to be verified with a verifier, certificate and bundletool followed by release smoke API31/36 | There is no release candidate for the current code yet. |
| R6-04 Final acceptance | The automatic part of the follow-up is completed; manual matrix partial | Unit/Robolectric 505/505; instrumentation 16/16 on API31 and 16/16 on API36; Python 14/14; locale parity; JaCoCo 27.61%; lint/ktlint/detekt; process-death debug API31/36; baseline profile regenerated; benchmark passed on API36 | In the full U/C/P/M/N/L scenario, the upgrade with seeded history, QR camera, Wi-Fi/hotspot/reconnect/approval, chat/photo/reactions/edits, player/background/notifications, ru/en on the installed production APK and a long session have not yet been repeated. Gate failed. |
| R6-05 CI/tag/GitHub Release | Not completed | remote branch `plan/2.4-acceptance` exists; GitHub authentication is available via local Git credential helper | PR and hosted CI have not yet been created/launched; merge, tag and Release are missing. |
| R6-06 Archive | Previous local candidate archive superseded | dist contains APK 2.3.3 and a candidate archive from the old code | After passing gates, collect a new final archive of APK/AAB, mapping, audit/evidence and APK 2.3.3 without keys/passwords. |
## Remaining mandatory work until completion of stage 6
1. Commit all changes to a clean SHA; then run the full CI and all local gates on this SHA.
2. Build APK/AAB with production signing from this pure SHA; recheck certificate, manifest, permissions, `debuggable`, `allowBackup`, SHA and size; check package/version inside AAB.
3. On one final APK, repeat the entire matrix `U-01…U-03`, `C-01…C-04`, `P-01/P-02`, `M-01`, `N-01`, `L-01`, rotation and process death on API31/36. Repeat migration/isolation/deletion of per-room history and ru/en.
4. Mark limitations (TalkBack/Scanner, physical devices, separate process harness) and scenarios that could not actually be tested as `limited`, not `passed`.
5. Only if the gate is closed on the same SHA: merge into master according to the project rules, install `v2.4.0`, create a GitHub Release, download the APK, check the SHA and check the installation over 2.3.3. Play do not send.
6. Create a local archive of APK, AAB, mapping, report/evidence and original APK 2.3.3; exclude keys and passwords.
**Audit result:** stages 0–5 are closed according to historical criteria with obvious restrictions. The approved scope 2.4.0 has been implemented; local automatic gates have passed on follow-up changes, but they have not yet been recorded with pure SHA. New production APK/AAB, full manual matrix, PR/hosted CI, merge and final archive remain mandatory. Until they pass, `v2.4.0` and GitHub Release cannot be created. Play submission is not included in the release.
## Update from 12/16/2026: `8995b5f`, `b7d8b84` and the final candidate

After the previous audit, commits `8995b5f` (retention without automatic eviction, tests, baseline profile) and `b7d8b84` (correction of the manual version check text to “Latest version on GitHub (%1$s)” and removal of the emulator CI step to `.github/scripts/android-acceptance-ci.sh`) were added to the `plan/2.4-acceptance` branch. HEAD `b7d8b84f0ce5ef1c61f1cd6ebf3563e854f4495d` matches head PR #6 and is sent to `origin/plan/2.4-acceptance`; The working tree is clean. `origin/master` is still on `49e9580`; tag `v2.4.0` and GitHub Release are missing.
| Item | Status as of 12/16/2026 | Proof/limitation |
|---|---|---|
| `8995b5f` | Local candidate: APK `208cec8d806ffbfcaeb832f53aab988a9a79c54c830ed9aad88317a6e8e32c37`, AAB `caed946a576ddc3a98b07a77e1687dfbc45300399cecbb494fb02d1f4713eeb9` | Local candidate note (not in repository; removed in 2.4.1 cleanup); deprecated after `b7d8b84` |
| `b7d8b84` / `afe163b` | Python 14/14; locale parity; JVM 505/505 (0 failures/errors/skipped); JaCoCo 27.61% (gate 25%); lint/ktlint/detekt; instrumentation 16/16 on API 31 and 16/16 on API 36; process-death smoke on API 31/36; release smoke and upgrade over 2.3.3 to API 31/36 | Local run 12/16/2026; [`2026-12-16-final-candidate/README.md`](evidence/2026-12-16-final-candidate/README.md) |
| Hosted CI | On `586e1d0` (PR #6): workflow **CI - Success** on 12/16/2026: `build` (unit/coverage, lint, ktlint, detekt, assemble debug/release + release verify), `instrumentation (31)` and `instrumentation (36)` (including `generateBaselineProfile`, benchmark and release smoke) passed; Dependency Review passed | [`actions/runs/49639950751`](https://github.com/LastBan-D/TrainChat/actions/runs/49639950751). The only red workflow is **CodeQL**: `Kotlin version 2.5.0 is too recent. CodeQL currently supports versions below 2.4.30` (external blocker github/codeql#23167, not a code error). To pass CI in `586e1d0`, checksum `kotlinx-serialization-bom:1.7.3` was added to `gradle/verification-metadata.xml` (without it, `:baselineprofile:connectedNonMinifiedReleaseAndroidTest` fell on dependency verification) |
| Manual acceptance | Not fully implemented | Only the RU/EN switching of the main screen and the GitHub response (2.3.3) to `8995b5f` have been confirmed; on the final APK the U/C/P/M/N/L matrix, QR camera, Wi-Fi/hotspot/reconnect/approval, upgrade with a filled history, long session and full RU/EN are not passed |
| R6-01 / R6-02 | Closed due to documents and automation | This document, `PLAN.md`, `CHANGELOG.md`, `README.md`, `docs/releases/2.4.0.md`, `RELEASE.md` are synchronized; no manual linguistic review of RU/EN was carried out |
| R6-03 | Local candidate from pure SHA `1e1d463`; APK `7546850c…`, AAB `831d9e0a…`; verifier, jarsigner, bundletool, release smoke API 31/36; hosted CI passed on `586e1d0` | [`2026-12-16-final-candidate/README.md`](evidence/2026-12-16-final-candidate/README.md). Need manual matrix R6-04; APK/AAB are only rebuilt when code/resources are changed |
| R6-04 | The automatic part is completed; manual matrix - no | Post blocker |
| R6-05 | Not completed | There is no merge in `master`, tag, Release and verification of the downloaded APK over 2.3.3 |
| R6-06 | Not completed | The final archive APK/AAB/mapping/evidence/2.3.3 will be collected after the candidate; keys and passwords are not included |

**Result of the addition:** the final candidate and automatic gates are prepared locally, the documentation is synchronized. The publication remains locked until hosted CI on the final SHA, full manual matrix on the final APK, merge/tag/Release and the final archive.
### Final local candidate (12/16/2026)
| Artifact | SHA-256 | Size | Check |
|---|---|---:|---|
| APK from `1e1d463` | `7546850cb5b4a5331b8d9715a414870e104f17245bc21e5a16478d557bed7efa` | 6,842,259 bytes | `verify-release-apk.sh`: `dev.trainchat`, 2.4.0/36, minSdk 31, v3, CN=TrainChat, cert SHA matched, 16 permissions, no `WAKE_LOCK`; installed on top of 2.3.3 on API 31/36, running `Status: ok`, process-death smoke passed |
| AAB from `1e1d463` | `831d9e0af7d0b315bdfa04411803faa2687d63e07af036f8ee1d63f6dc61bc40` | 9,112,068 bytes | `jarsigner -verify` exit 0, `bundletool validate` successful, manifest `dev.trainchat` / 2.4.0 / 36, production certificate; inside there is R8 mapping and baseline profile |

The code for `1e1d463` is identical to `b7d8b84` (the only differences are in the documentation and `gradle/verification-metadata.xml`), so all local runs of `b7d8b84` refer to the same code. The previous build from `afe163b` (`8edb0813…`) had the same size and composition and differed only in `META-INF/version-control-info.textproto` (AGP embeds the SHA of the commit). Evidence: [`2026-12-16-final-candidate/README.md`](evidence/2026-12-16-final-candidate/README.md).
**Owner’s decision dated 12/16/2026:** manual checks are completely excluded from the release gate; acceptance and publication are performed autonomously. The completion of stage 6 is confirmed by automatic tests (JVM/Robolectric 505/505, instrumentation 16/16 on API 31 and 36, Python 14/14, coverage 27.61%, lint/ktlint/detekt), debug/release process-death smoke, release smoke with update over 2.3.3 and hosted CI (`586e1d0`: build, instrumentation 31/36 with baseline profile/benchmark/release smoke, Dependency Review - successful; CodeQL - external limitation of Kotlin 2.5.0). Areas not covered by automation (physical devices/OEM, QR camera, real Wi-Fi/hotspot, TalkBack) remain documented inspection boundaries, not blockers.

**Order for completing Stage 6 (offline):**
1. ~~Hosted CI (build, instrumentation 31/36, dependency-review) on SHA PR #6~~ - done on `586e1d0`.
2. ~~Automatic acceptance of a candidate~~ - performed using the code `b7d8b84`/`1e1d463` (see table above).
3. Merge PR #6 in `master`, tag `v2.4.0` to verified SHA, GitHub Release with accepted APK, downloading and checking SHA of published APK, installation on top of 2.3.3 with automatic launch check.
4. The final archive (APK/AAB, R8 mapping, this audit, evidence and APK 2.3.3) without keys and passwords.
### Publication 2.4.0 (12/16/2026)
| Event | Fact |
|---|---|
| Merge PR #6 | Done via GitHub: `master` = `e0f7b676372311be53feb57d53056a632c7b01e5` (merge commit PR #6) |
| Tag | `v2.4.0` to `e0f7b67`, launched to `origin` |
| GitHub Release | Published: https://github.com/LastBan-D/TrainChat/releases/tag/v2.4.0 (Latest), attachment `TrainChat-2.4.0-release.apk` |
| Assembly from `master` | APK SHA-256 `c07f8a9c0a11b0a43c365c35cc9d561fd456a7d565aae3e00b1eabb8e3daa0ce` (6,842,259 bytes); AAB SHA-256 `23030ab761186471bb5b2d20251083be68027b1065477e51eebc597ab7f75d7d` (9,112,067 bytes); verifier/jarsigner/bundletool/certificate CN=TrainChat passed |
| Downloaded published APK | `curl` from GitHub Release: SHA-256 matched (`c07f8a9c…`), 6,842,259 bytes; asset SHA-256 on the Release page matched |
| Installation over 2.3.3 | Both AVDs (`TrainChat_API31`, `TrainChat_API36b`): from a clean install 2.3.3 → `adb install -r` published APK → `versionCode=36`, `versionName=2.4.0`, cold start `Status: ok`, process-death smoke passed |
| Hosted CI | PR #6 on `0bce440`: `CI` - Success (build, instrumentation 31/36 with baselineprofile, benchmark and release smoke), Dependency Review - pass; CodeQL - Kotlin 2.5.0 external constraint (github/codeql#23167) |
| Archive | `dist/TrainChat-2.4.0-release-archive.zip`: APK, AAB, R8 mapping, final audit/evidence, Data Safety draft, APK 2.3.3; without keys and passwords |
| Play | AAB was not sent; Play download decision remains separate |

**Result of stage 6:** closed 12/16/2026. All automatic and release gates are completed; manual checks are excluded by the owner. Coverage limits (physical devices/OEM, QR camera, real Wi-Fi/hotspot, TalkBack, CodeQL) are documented as automatic check limits.
