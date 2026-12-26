# TrainChat - release readiness review

> **Historical document (superseded 2026-12-23).** The HOLD statements below describe the state before the owner decision of 2026-12-23: R-03 (signed production artifact, build record and signed acceptance matrix) was removed from 2.4.2 release scope, HOLD was lifted and release status became READY. Hosted CI and CodeQL Kotlin analysis are recommended post-release checks for 2.4.2 and remain gates for future releases; the 2.4.2 tag uses the simplified R-03-excluded procedure in [RELEASE.md](../../RELEASE.md#242-only-tag-procedure-r-03-excluded-owner-decision-2026-12-23). See [PLAN.md](../../PLAN.md#owner-decision-2026-12-23-r-03-removed-hold-lifted) and [RELEASE.md](../../RELEASE.md). Earlier review findings and measurements remain historical evidence for their own commits and are not current release blockers.

The latest published release recorded here is 2.4.1 at `6aa610a4059c8bb5866b94ab2dd2dd6e214d2953`. **2.4.2 remains on HOLD** pending final clean-commit signed acceptance, hosted CI/analysis disposition and build-bound publication verification. Local remediation is implemented on the uncommitted working tree and verified with debug instrumentation only. [Release 2.4.1](https://github.com/LastBan-D/TrainChat/releases/tag/v2.4.1) · [Current release criteria](../../PLAN.md#5-release-decision-and-handoff)

## Remediation progress (2026-12-21 local working tree)

The R8-01–R8-10 code and tooling changes are present as uncommitted edits on `release/2.4.1` at `248811d`. Nothing below is final signed acceptance; it records what was verified locally and what remains before publication.

| Slice | Local implementation and verification | Remaining release evidence |
|---|---|---|
| R8-01 | `release_report.py` validates schema 2 strictly and is shared by direct, combined and manifest paths. It checks candidate bytes/SHA/version/source timestamps, role/API uniqueness, QR round-trip payload identity, U-01 per-device preserved data, stale notification fixture, process-death PID changes, C-04 queued delivery/video recovery, L-01 soak/PSS/PID/restart evidence, and debug storage plus 2.3.3/2.4.1 legacy migration workloads against `tools/acceptance_policy.json`. `release_matrix.py` combines only fully validated input reports, archives superseded failures, keeps failed rows failed until a clean rerun, and records component sources. Python suite: 46/46 pass, including negative tests for artifacts, roles, source commit, malformed JSON, OOM/read failures, missing/over-budget migration and forged statuses. | The automated matrix has not been run against a final signed APK built from a clean verified commit. All 12 signed rows, including a signed L-01 soak of at least 1,800 s and full two-client U/C/P/M/N flows, still require a passing report for that exact APK. Saved reports for stale APK `3a7c614...` are diagnostic only and fail the stronger validator (schema/missing checks/missing migration). |
| R8-02 | `release_build_record.py build` captures clean source/version/certificate/toolchain data and the isolated Gradle build log and rechecks clean status and unchanged commit when hashing APK/AAB/mapping and same-commit debug artifacts. `release_manifest.py create` now requires `--build-record` and `--acceptance`, validates completed record types/timestamps/artifacts, compares AAB-embedded mapping, recomputes the complete acceptance verdict and debug artifact identities, and rejects mismatches before printing the one-line manifest. Disposable-repo tests cover positive round-trip/tag verification and negative tampering cases. | No final clean-commit build record or signed artifacts exist yet; hosted CI/build/instrumentation links on the final SHA are unavailable. |
| R8-03 | Content revisions invalidate cached fingerprints prior to merge/publication; unknown-revision selection clears the cached hash and revalidates bytes. `addedAt`/`lastPlayedAt` preserve ordering. Robolectric store/coordinator tests and `MediaLibraryRefreshTest` pass on API 31 and 36. | Final signed P-02 two-client observation remains part of the signed matrix. |
| R8-04 | Room and process tokens bind quick replies to the originating notification. Receiver/gateway reject stale-room, stale-process and missing-context actions; `NotificationStaleReplyTest` passes on both APIs and is required by N-01 validation. | Signed two-client N-01 (valid reply, both stale-action limitations, new reply, keyguard media controls) remains open. |
| R8-05 | The Kotlin Gradle plugin/compiler is now pinned to 2.4.21, within the pinned `github/codeql-action` v4.39.7 / CodeQL CLI 2.27.7 extractor's `<2.4.30` range. Local `:app:compileDebugKotlin` passes with the refreshed dependency locks and verification metadata. The workflow retains manual `:app:assembleDebug --no-build-cache`. | The Kotlin version incompatibility is removed. A successful hosted Kotlin analysis on the final source SHA is still required before release. |
| R8-06 | Implemented bounded encrypted per-room store (`manifest.enc`, immutable encrypted chunks, content-hashed encrypted attachments), 50-message initial window and on-demand older pages with scroll anchoring in `ChatScreen` and `ChatDock`, immediate bounded record commits outside Main, read-by-ID/retry/mark-all-read over the room index, and a 4 MiB decoded-photo LRU. Legacy 2.3.3/2.4.1 migration uses a streaming authenticated reader and streaming JSON parser into staging, verifies every chunk/attachment and atomically renames active storage; the source stays until commit and retry preserves it. Local full instrumentation on API 31/36 passed all six workloads, all messages/photos verified; both 5,000-message formats passed within policy (14.37–20.21 s, 107.2–114.9 MiB sampled PSS delta). | Signed L-01 storage/migration evidence must be rerun with the final signed matrix; signed 30-minute soak remains open. The UI keeps pages that the user explicitly requested until a room switch (no hard page eviction; loaded page text/photos can still grow on a full manual scroll), while decoded bitmaps are capped at 4 MiB. |
| R8-07 | Localized fallback labels for participant/video names and new history strings; RU/EN parity passes `check_locales.py`, and English Robolectric fallback/formatter tests pass. | Keep closed unless a regression appears in final checks. |
| R8-08 | Added `docs/releases/2.4.2.md`, changelog entry, updated plan/review/RELEASE.md/build-record and manifest CLI instructions, screenshot/link checks, and local evidence archive under `docs/reviews/evidence/2026-12-21-2.4.2-local/` plus ignored `dist/2.4.2-local/`. | Final signed artifact/CI archive and external issue-template verification remain pending; candidate wording stays HOLD. |
| R8-09 | Rebind logic uses active player generation for `VideoArea`/anchor collection; media-match policy gates remote anchors/commands while local controls stay active and restores sync after rematch. Policy tests and debug `PlaybackControllerReleaseTest` pass on API 31/36. | Signed P-01 (including actual video after system Stop on the open screen) and P-02 mismatch/rematch on two signed clients remain open. |
| R8-10 | History read errors switch chat to encrypted per-room pending storage; outgoing/incoming acceptance waits for a durable pending write; failures reject without sending/ack or visible append. Retry merges pending records into recovered history exactly once, commits before clearing pending, and remains retryable after failed pending/migration commits. Clear removes room, pending, staging and attachment files. Focused JVM fault-injection tests cover read error, failed pending write, merge idempotence, paged pending retry and migration retry; `ReleasedHistoryMigrationTest` and `MultiRoomHistoryTest` pass on both APIs. | Signed N-01/M-01 and read-error recovery evidence with the final signed APK remain part of the signed matrix. |

### Local verification on 2026-12-21

- Working tree: `release/2.4.1` at `248811d`, uncommitted. Debug app APK 71,224,478 bytes, SHA-256 `7654f06449764fad2b4a8adc0fdf7ad06fce24b642217fac868407419a38ee8c`; debug test APK 2,977,658 bytes, SHA-256 `d6baf1fc35b75f0ce3e48d54486d3adfc95954b3fee46316325b65d6111e3218`.
- JVM/Robolectric: **569 tests in 81 suites, 0 failures/errors/skipped**; JaCoCo line coverage **34.57%** (minimum 27%). Python: **46/46**. Locales: `check_locales.py` passes. Lint: **0 errors, 58 warnings, 5 hints**. ktlint and detekt pass. Debug app/test APKs build successfully.
- Debug instrumentation: **25/25 passed on API 31 (`emulator-5554`) and 25/25 on API 36 (`emulator-5556`)**. Raw L-01 bundles and machine-readable storage results are in `docs/reviews/evidence/2026-12-21-2.4.2-local/`; the most recent full connected-test report remains local under `app/build/outputs/androidTest-results/connected/debug/`.
- L-01 storage measurements (policy: open ≤5 s, write/read ≤25 s for 1,000/2,500 and ≤40 s for 5,000, sampled PSS delta ≤128 MiB, encrypted file ≤64 MiB):

| API | Messages / photos | Encrypted MiB | Write s | Open ms | Read s | Max PSS delta MiB |
|---|---|---:|---:|---:|---:|---:|
| 31 | 1,000 / 100 | 9.90 | 2.77 | 128 | 1.11 | 75.7 |
| 31 | 2,500 / 250 | 24.76 | 6.19 | 212 | 2.26 | 13.2 |
| 31 | 5,000 / 500 | 49.52 | 12.63 | 310 | 4.52 | 23.2 |
| 36 | 1,000 / 100 | 9.89 | 3.36 | 273 | 1.80 | 37.2 |
| 36 | 2,500 / 250 | 24.73 | 8.29 | 186 | 3.32 | 9.6 |
| 36 | 5,000 / 500 | 49.47 | 15.47 | 348 | 6.18 | 7.7 |

- Legacy migration measurements (policy: ≤60 s and ≤160 MiB sampled PSS delta per 5,000-message format; both 2.3.3 single-file and 2.4.1 per-room measured and all messages/photos verified after migration):

| API | Format | Migration s | PSS delta MiB |
|---|---|---:|---:|
| 31 | 2.3.3 single-file | 16.10 | 111.5 |
| 31 | 2.4.1 per-room | 14.37 | 114.9 |
| 36 | 2.3.3 single-file | 20.21 | 112.6 |
| 36 | 2.4.1 per-room | 18.19 | 107.2 |

### Remaining blockers (2.4.2 stays HOLD)

Additional hardening from the independent diff review: pending overlay now carries delete tombstones and room-wide read state, serializes full-snapshot merges so stale in-flight snapshots cannot drop accepted records, and waits for pending clear work under the history lock; unbound/missing-room legacy history remains untouched on staging fallback; quarantined `.bak` manifests block all mutators until explicit clear; merged duplicate library entries keep the retained URI's own revision; streaming decryption has JVM unit tests plus real-Keystore tampered/truncated/invalid-version instrumentation coverage; the storage validator requires the instrumentation test identity; and the P-01 runner verifies player media/position recovery after process death.

1. Final clean commit on the release branch and PR/master hosted `build`, API 31/36 instrumentation and `dependency-review` results; R8-05 analysis or owner-approved alternative on that SHA.
2. One signed APK/AAB/mapping set built from that commit with a finished build record and same-commit debug artifacts; `release_manifest.py create` must pass against a complete 12-row signed matrix.
3. Signed acceptance matrix on fresh AVDs covering all 12 rows, including R8-10 read-error/recovery checks, C-04 queued chat/video recovery, P-01/P-02 actual playback/recreation/mismatch, N-01 stale reply and media controls, and a signed L-01 soak ≥1,800 s with storage/migration evidence.
4. Publication decision (separate owner approval; no tag, GitHub Release or Play submission). Physical/OEM behavior, real Wi-Fi/hotspot, physical QR camera and TalkBack remain documented AVD coverage limits.

## Current review of 2.4.2

The [implementation plan](../../PLAN.md) translates the findings below into implementation steps and regression tests.

The review covered the working tree at `248811d` on `release/2.4.1`, including local edits and untracked files. The local `origin/release/2.4.1` ref was four commits ahead at `79a2862`. The review used the active checkout for source and tests, and compared the Git refs without integrating either branch. It covered room connection and restoration, chat and storage, media and playback, notifications, localization, build tooling and CI. The signed APK already on disk had SHA-256 `3a7c614ce5e77c4404f4cc11170447915c0311b6cfd6e3c236fc20f001bd719b`.

| Check | Result |
|---|---|
| JVM/Robolectric | 523/523 in 76 suites. JaCoCo line coverage 27.33% against a 27% threshold. |
| Python and localization | 23/23 Python tests. RU/EN resource and placeholder checks passed. |
| Gradle | Debug app and test APKs built. ktlint and detekt passed. Lint reported 0 errors, 51 warnings and 5 hints. |
| Debug Android instrumentation | 19/19 on each fresh API 31 and API 36 AVD. The history measurement test records OOM as a measurement outcome, so its JUnit result can still pass. |
| Signed 2.4.2 APK | SHA-256, production certificate and manifest checks passed. After force-stop and relaunch, Home opened on both AVDs. |
| Signed 2.4.2 AAB | `bundletool validate` and `jarsigner -verify` passed. The signer matched the APK and the embedded R8 mapping matched the local mapping. `jarsigner` reported warnings about the self-signed certificate, missing signature timestamp, and streaming JAR reads. |

The repeated debug run used app APK SHA-256 `fa3553da022694af58b834136078e3cfdc1412affd8c22d2dff5c9b0c93fc75b` and test APK SHA-256 `f4129b22d8578d09e3bb0998be751728b0adbe7b65d2257b910f53dab1162c80`. Signed artifact validation and Home smoke used the APK and AAB already on disk. Hosted CI on the final 2.4.2 commit, full two-client production acceptance, and behavior on physical devices remain outside this run.

### Large-history reproduction

The repeated debug instrumentation run reproduced Java heap exhaustion with 5,000 messages and 500 photos on both APIs. The 2,500-message reads succeeded in 21.52–24.41 seconds. These are elapsed times on the review emulators. Sampled PSS covers the instrumented process.

| API | Messages / photos | Encrypted MiB | Write s | Read s | Sampled read peak PSS MiB | Read outcome |
|---|---:|---:|---:|---:|---:|---|
| 31 | 1,000 / 100 | 9.74 | 5.69 | 4.44 | 250.83 | All messages matched |
| 31 | 2,500 / 250 | 24.36 | 14.40 | 24.41 | 244.97 | All messages matched |
| 31 | 5,000 / 500 | 48.73 | 54.92 | 40.39 | 247.31 | Java heap exhausted |
| 36 | 1,000 / 100 | 9.73 | 3.55 | 3.40 | 249.29 | All messages matched |
| 36 | 2,500 / 250 | 24.34 | 25.34 | 21.52 | 246.05 | All messages matched |
| 36 | 5,000 / 500 | 48.68 | 72.21 | 99.75 | 292.04 | Java heap exhausted |

The API 36 read and write phases totalled 225.77 seconds in this run and 243.21 seconds in a previous run. The acceptance runner currently allows 240 seconds for the entire instrumentation command, including setup and assertions. The timeout needs to reflect the measured workload and report a timeout as a failed check. The storage format currently reads and writes complete snapshots. R8-06 requires a read/write and memory budget, full history preservation and migration recovery if the format changes. [History store](../../app/src/main/java/dev/trainchat/data/MessageStore.kt#L264) · [Instrumentation](../../app/src/androidTest/java/dev/trainchat/data/LargeHistoryMeasurementTest.kt) · [Runner](../../tools/release_matrix.py#L474)

### Candidate acceptance evidence

These are results from saved runs against the local signed APK. Repeat the required checks against the APK from the final verified source commit.

| Row | Evidence or open work |
|---|---|
| U-01 | Open. Verify that texts, photos, reactions, settings and recent rooms survive both 2.4.1 upgrade orders and the separate 2.3.3 migration. |
| U-02/U-03 | Saved runs show bidirectional text on mixed 2.4.1/2.4.2 in both upgrade orders and on a clean 2.4.2 pair. |
| C-01/C-02 | Saved runs cover invalid room-code rejection, retry and permission recovery. Separate debug instrumentation covers synthetic QR rendering and decoding. The saved C-01 reports lack the QR fixture entry. Physical camera and hotspot behavior remain outside these runs. |
| C-03/C-04 | Open. Confirm approval dismissal, timeout and retry. After network loss, verify queued messages, video playback recovery and duplicate prevention. |
| P-01/P-02 | Open. Confirm two-client play/pause/seek, rotation, fullscreen, recreation after Stop and playback isolation with different files. |
| M-01/N-01 | Open. Confirm the full chat and return-to-video flow, background notifications and valid quick reply. Verify rejection after a room change or process restart. |
| L-01 | The saved 1,819.91-second signed soak passed delivery and photo recovery on both clients. Storage reads failed on both APIs. R8-06 remains open. |

The saved reports include UI automation failures. Those rows need another run and diagnosis before assigning an app defect. The combined report marked L-01 `passed` and the overall result `incomplete`.

### Follow-up findings

- **R8-01, P1.** Replaying `2.4.2-matrix-functional.json` and `2.4.2-matrix-soak-verified.json` reproduced an L-01 result of `passed` with documented `out_of_memory` reads on both APIs. The overall result was `incomplete` and the command exited 1. The direct path also validates only the presence of the storage report. The combiner's positive test currently passes with fixtures containing workload counts but no read/write outcomes. Require successful outcomes and enforce the agreed budgets in both paths. [Combining reports](../../tools/release_matrix.py#L149) · [Direct run](../../tools/release_matrix.py#L733) · [Combiner test](../../tools/test_release_matrix.py#L61)
- **R8-01, P1, additional acceptance gaps.** Missing QR instrumentation is ignored and a QR failure becomes `debug_error` while the room-code path can still pass C-01. The compatible upgrade runner checks the seeded chat, photo and reaction during the mixed-version phase. After the second upgrade it verifies recent rooms, settings and the mixed-phase messages, leaving the seeded photo and reaction unchecked on the second upgraded device. The aggregator verifies the baseline version code for current reports and checks the published hash only for the historical 2.4.1 report format. C-04 sends only before the disconnect and after reconnect, so it leaves queued delivery and player recovery untested. [C-01 handling](../../tools/release_matrix.py#L711) · [Upgrade checks](../../tools/release_acceptance.py#L403) · [Baseline validation](../../tools/release_matrix.py#L90) · [C-04 runner](../../tools/release_matrix.py#L197)
- **R8-02, P1.** Manifest creation records `HEAD` and the supplied artifact hashes. A clean checkout and a matching embedded AAB mapping establish the current checkout and artifact consistency. The tool still needs a build-time source record and a passing acceptance report as inputs. Verify that both describe the same artifact and verified commit before tagging. [Manifest creation](../../tools/release_manifest.py#L55)
- **R8-03, P2, code finding.** A scan can retain the previous SHA-256 when a file changes at the same URI. Library selection reuses that cached value. Add a replacement-and-rescan case that verifies the new fingerprint is used. [Merge](../../app/src/main/java/dev/trainchat/media/MediaLibraryStore.kt#L248) · [Selection](../../app/src/main/java/dev/trainchat/ui/screens/LibraryScreen.kt#L113)
- **R8-04, P2.** The signed N-01 runner exercises a valid quick reply. Add the stale-action cases after a room change and after process restart. [Notification runner](../../tools/release_matrix.py#L419)
- **R8-09, P2, code findings.** The player screen creates a replacement ExoPlayer after system Stop. The video view and remote anchor collection can retain the released instance. The different-file warning also leaves remote synchronization active. P-01 needs a Stop/Play check on the open screen. P-02 needs assertions on playback and seek while files differ and on recovery after selecting the same file. [Video view](../../app/src/main/java/dev/trainchat/ui/player/VideoArea.kt#L91) · [Remote anchor collection](../../app/src/main/java/dev/trainchat/ui/screens/PlayerScreen.kt#L217) · [Sync coordinator](../../app/src/main/java/dev/trainchat/di/SyncCoordinator.kt#L88)
- **R8-10, P1, reproduced with a focused JVM test.** After a history read error, persistence is suppressed to protect the old file. A temporary test injected `HistoryLoad.Error`, verified an outgoing message reached the transport and appeared in the room, then switched rooms and verified the message disappeared with zero writes. The full composer, notification reply and incoming chat share the readiness rule that accepts the room in `HistoryIssue.Read`. The fix needs durable recovery or explicit rejection, with coverage for incoming messages, switching rooms, restarting the process and retrying the original read. [Read and switch paths](../../app/src/main/java/dev/trainchat/chat/HistoryPersistence.kt#L185) · [Chat readiness](../../app/src/main/java/dev/trainchat/chat/ChatRepository.kt#L272) · [Existing file-preservation test](../../app/src/test/java/dev/trainchat/chat/ChatRepositoryTest.kt#L2149)

## Earlier 2.4.2 candidate checks

- **R8-02.** The candidate manifest for the accepted APK/AAB/mapping is bound to the source SHA and stored in the annotated tag message. When creating a manifest, the mapping from the AAB archive is checked. Workflow checks the SHA checkout against the SHA of the event and reads the manifest from this tag. The published APK checks cover size, SHA-256, package, SDK, full list of permissions, version and production certificate. Negative tests rejected lightweight tag, another commit, inappropriate mapping, APK with changed bytes but the same size, wrong package, target SDK, changed permission, and wrong certificate. The final manifest is compiled on the accepted clean commit. The project tag and release 2.4.2 were not created in this review. [Release order](../../RELEASE.md) · [Tests](../../tools/test_release_manifest.py) · [SHA semantics of the release event](https://docs.github.com/en/actions/reference/workflows-and-actions/events-that-trigger-workflows#release)
- **R8-01.** Two production runs were carried out on API 31/36. In the first, from 2.4.1 to 2.4.2, the guest was first updated, in the second, the host was first updated. Both devices saw messages created before the update. The mixed couple exchanged more messages back and forth. After updating both devices and forcing the processes to stop, the active room and its chat were restored via Return to room. JSON results are stored locally in `dist/2.4.2-upgrade-guest.json` and `dist/2.4.2-upgrade-host.json`. In the repeated clean launch of the signed APK API 31/36, manual code entry after camera failure, approval and text in both directions took place. Hosted CI smoke builds with a time signature are enabled for both APIs. The rest of the production matrix is ​​not completed, R8-01 remains open. [Acceptance run](../../tools/release_acceptance.py) · [CI script](../../.github/scripts/android-acceptance-ci.sh)
- **Artifacts.** Local candidate built from the current working copy, version 2.4.2, `versionCode 38`. APK SHA-256 `3a7c614ce5e77c4404f4cc11170447915c0311b6cfd6e3c236fc20f001bd719b`. AAB SHA-256 `2f714e61851f210c14238d73916221581b9767d0a28ca5b24e334e623b66c3c4`. The APK passed the production certificate and Android manifest verification, a clean installation and a smoke restart on API 31/36. AAB passed `bundletool validate` and `jarsigner -verify`, the AAB certificate matched the APK, the mapping matched the entry inside AAB. Tag annotation generation and reading are tested with these files in a separate test Git repository.
- **Local checks.** 513 JVM/Robolectric without errors or omissions, JaCoCo 27.64% at 27% threshold, Python 18/18, locale check, lint, ktlint, detekt and debug build, release, AAB and APK verification, and instrumentation tests. On a reused debug installation, the media access denial test did not wait for the dialog on both APIs. After a clean install, a full replay gave 16/16 on API 31 and 16/16 on API 36. Hosted CI for new changes has not yet been launched.
### Earlier 241-second soak

At the request of the owner, collection was stopped after 241 seconds. Five paired PSS measurements have been accumulated: API 31 - 44,223 KB initial, 44,295 KB peak, 44,115 KB last; API 36 - 39,013 KB initial, 39,089 KB peak, 39,002 KB last. There were no periodic exchanges during this run, and the resulting logcat analysis was not run. This data does not support L-01 and does not close R8-01. Partial JSON saved locally in `dist/2.4.2-soak.json`.

## Historical findings from the 2.4.1 review

P1 blocks the next release. P2 requires a decision and the result to be recorded in the candidate's report. P3 refers to accuracy of documentation and localization.
### F01 · P1 · Automated matrix does not exercise signed APK scenarios
Plan 2.4.0 marked U/C/P/M/N/L as completed on one APK. The actual CI runs instrumentation and process restart on **debug** on API 31/36. Minified APK with a temporary key is verified against API 36 by installation, launch and PID. `process_death_smoke.py` does `force-stop`, starts the Activity and checks Home. Migration tests on the device create 2.3.2/2.3.3 fixtures. The release history of 2.4.1 records the installation on top of 2.3.3, and the transition 2.4.0 → 2.4.1 performed in this review confirms the installation and cold start. Saving previously created data and restoring an active Chat/Player/Join after the death of the process remains without proof for the production path. [CI AVD](../../.github/scripts/android-acceptance-ci.sh#L6) · [Release smoke](../../.github/scripts/android-acceptance-ci.sh#L30) · [Process-death smoke](../../tools/process_death_smoke.py#L23) · [Migration fixtures](../../app/src/androidTest/java/dev/trainchat/data/ReleasedHistoryMigrationTest.kt#L23)

**Closing R8-01.** Link U/C/P/M/N/L to executable scripts. Before updating, create data on the previous signed release, then check it on the final APK. Separately run two-client paths, an active session after kill and a long session. Record version, SHA-256, API, roles, expected result and actual result for each line.
### F02 · P1 · CI and publication are not associated with accepted APK end-to-end verification

In the instructions, `dependency-review` and assembly checks are called mandatory on the same SHA. `dependency-review` runs on PR, and the final merge commit checks the CI of the `push` event. For 2.4.1 there are successful runs of both stages, but the rule of one SHA in the instructions is at odds with the workflow setting. After publishing, workflow compares the version and certificate. The SHA-256 of the downloaded APK is calculated and output, but the expected SHA-256 of the accepted candidate is not transmitted to the workflow. The script takes `versionCode`/`versionName` from the string `package`, but skips `applicationId` and `targetSdk`, and checks the permissions by the number and absence of `WAKE_LOCK`. The permission check should also reject a changed permission set. For 2.4.1, the hash and metadata are additionally verified. [Current release instructions](../../RELEASE.md#1-checks-before-tagging) · [Dependency review](../../.github/workflows/dependency-review.yml#L3) · [Checking published APK](../../.github/workflows/verify-tag.yml) · [Checking manifest and hash](../../.github/scripts/verify-release-apk.sh#L65) · [SHA on GitHub Actions](https://docs.github.com/en/actions/reference/workflows-and-actions/events-that-trigger-workflows#pull_request)

**Close R8-02.** Record individual SHAs and check references PR and `master`. Before the tag, save the acceptance manifest with SHA sources and APK/AAB/mapping checksums. Check the published APK against the expected hash from this post. Check package `dev.trainchat`, current SDK and approved set of permissions by name. Confirm that a mismatch stops the check.
### F03 · P2 · The media library can merge different files and delete a temporarily unavailable entry

`MediaLibraryStore` merges records by name and size if at least one does not have SHA-256. With two different URIs, this may hide one of the files, and if the URI is merged, the duration and stored hash may refer to different original entries. The scanner additionally treats `null` and any errors opening the handle as a missing file and removes the entry from the media library at full MediaStore resolution. For the SAF provider, `null` may indicate a temporary failure. Both behaviors follow from the code. The original files remain on the device. [Merging Records](../../app/src/main/java/dev/trainchat/media/MediaLibraryStore.kt#L230) · [Check Availability When Scanning](../../app/src/main/java/dev/trainchat/media/MediaStoreScanner.kt#L14) · [ContentResolver Contract](https://developer.android.com/reference/android/content/ContentResolver#openAssetFileDescriptor(android.net.Uri,%20java.lang.String))

**Closing R8-03.** Distinguish between a confirmed match and a metadata match. Save the recording if the provider or permission is temporarily unavailable. Check the saving of two files with the same name and size, deduplication of the proven duplicate and restoration of access after an error.
### F04 · P2 · Notification quick reply depends on the current room

`ChatNotifier` Creates a quick reply action without a room or session ID. `ReplyReceiver` passes the text to `AppGraph`, and `chat.send` specifies the room at the time of sending. Checking the current state inside `ChatRepository` protects the sending already in progress, but does not check against the original notification. When the action is obsolete and the room is changed, the code allows the selection of a new recipient. The conclusion is made based on the code; whether this is due to a user script on a specific version of SystemUI has not been checked separately. [Notification Action](../../app/src/main/java/dev/trainchat/notify/ChatNotifier.kt#L54) · [Recipient](../../app/src/main/java/dev/trainchat/notify/ReplyReceiver.kt#L11) · [Send Route](../../app/src/main/java/dev/trainchat/di/AppGraph.kt#L298) · [Chat Session Context](../../app/src/main/java/dev/trainchat/chat/ChatRepository.kt#L240)
**Close R8-04.** Pass source room context and validate it when sending. In N-01, add a quick response during an active session, after changing rooms and after restarting the process.
### F05 · P2 · CodeQL did not give results for Kotlin on the release SHA (historical finding)

On `6aa610a`, task `analyze` completed `failure`. According to the repository, the reason is related to Kotlin 2.5.0. The support request for this version remains open. Pinned versions and successful `dependency-review` on PR confirm dependency control, and analysis of Kotlin sources remains incomplete. [CodeQL result](https://github.com/LastBan-D/TrainChat/actions/runs/49663669126) · [Kotlin 2.5.0 support](https://github.com/github/codeql/issues/23167) · [Dependency review PR #8](https://github.com/LastBan-D/TrainChat/actions/runs/49660315833)
**Closing R8-05.** Get a reproducible Kotlin analysis result on the selected toolchain or record the result of the agreed alternative parser on the candidate's SHA.
### F06 · P2 · The cost of opening and recording history increases with room size

Each reset saves a complete snapshot of the room's messages. When reading, the entire file is loaded into memory, and when writing, a new snapshot is serialized and encrypted. The current contract retains all history until cleared. Just passing short tests of this contract does not measure memory and duration for the accumulated photo history. This is a risk due to the storage structure. The threshold at which a user would notice latency or failure was not measured. [Storing history](../../app/src/main/java/dev/trainchat/data/MessageStore.kt#L264) · [Saving snapshot](../../app/src/main/java/dev/trainchat/data/MessageStore.kt#L327) · [Background recording](../../app/src/main/java/dev/trainchat/chat/HistoryPersistence.kt#L120)
**Closing R8-06.**Measure the opening, saving and memory peak on a large history with a photo in L-01. If the current format exceeds the agreed budget, save the user history when switching to suitable storage.
### F07 · P3 · Russian backup signatures are displayed in the English interface

If the interlocutor's name is missing, `Собеседник` is sent to the notification. If there is no file name, the scanner stores `Видео` as the name. The Python check looks for literals directly passed to the interface API, so these indirect paths pass. [Backup name in notification](../../app/src/main/java/dev/trainchat/notify/ChatNotificationCoordinator.kt#L35) · [Video name from MediaStore](../../app/src/main/java/dev/trainchat/media/MediaStoreScanner.kt#L63) · [Check localization](../../tools/check_locales.py#L24)
**Closing R8-07.** Use string resources for fallback captions and check EN with a missing participant name and video name.
### F08 · P3 · Current branch release documents lag behind GitHub Release

At the time of this review, `PLAN.md`, `RELEASE.md`, and `CHANGELOG.md` on branch `release/2.4.1` still treated 2.4.1 as a candidate. The separate PR #9 merge had updated the changelog and release notes on `master`. The 2.4.1 archive includes historical results from 2.4.0; their release association is documented in the changelog and original notes. For the next build, the candidate manifest should record each bundle's version and SHA. [Release status](../../RELEASE.md#release-status) · [Changelog](../../CHANGELOG.md#241--audit-fixes-published) · [Publication history in PR #9](https://github.com/LastBan-D/TrainChat/pull/9)
**Closing R8-08.** The plan status has been updated. When preparing the next patch, reconcile `RELEASE.md` and public notes with the publication record and capture the evidence in the candidate manifest.
## Historical checks for 2.4.1

| Check | Result |
|---|---|
| JVM/Robolectric, local | Re-run 513 tests in 75 suites, 0 failures/errors/skipped. JaCoCo 27.70% at 27% threshold. |
| Static checks and assembly | Calls `lintDebug`, `ktlintCheck`, `detekt`, `assembleDebug`, `assembleDebugAndroidTest` passed with the latest Gradle results. Lint reported 0 errors, 51 warnings, 5 hints. |
| Python, locally | 16/16. A separate `check_locales.py` passed. |
| Instrumentation, locally | API 31 and 36, 16/16 each on debug. `process_death_smoke.py` passed on both AVDs. |
| Production APK on AVD | On the latest APIs 31 and 36, 2.4.0 is installed and running. After `adb install -r` both devices reported 2.4.1/37. Smoke restart and Home passed on both versions and both APIs. |
| Two clients on production APK | Host API 31 created a room on a shared emulated Wi-Fi network. Guest API 36 denied access to the camera, entered using the code and received confirmation from the host. Both clients saw the other party's test message. Both have 2.4.1 installed. |
| Hosted CI | `build`, `instrumentation (31)` and `instrumentation (36)` were successfully completed on `6aa610a`. Both runs of `Verify release tag` passed. `dependency-review` green on PR #8, CodeQL failed. [CI final SHA](https://github.com/LastBan-D/TrainChat/actions/runs/49663669075) · [Tag](https://github.com/LastBan-D/TrainChat/actions/runs/49666896214) · [Publish](https://github.com/LastBan-D/TrainChat/actions/runs/49666998379) |
| Signed APK 2.4.1 | 6,855,851 bytes, SHA-256 `4fb6ca9c5260cf90efef0e60be66915568533babaae506ad2e6c74b9c2477008` matched GitHub and the local archive copy. `verify-release-apk.sh` passed, `aapt2` confirmed `dev.trainchat`, target SDK 36. `zipalign -c -P 16 4` passed. [APK Published](https://github.com/LastBan-D/TrainChat/releases/tag/v2.4.1) · [ZIP Alignment Check](https://developer.android.com/guide/practices/page-sizes) |
| Local archive 2.4.1 and AAB | The archive CRC has passed. AAB 9,114,636 bytes, SHA-256 `e69e9ddfe0766cce05e410e3aeb74e13a5b542c329c3648451051c1db3d39f63`. `bundletool 1.18.3 validate` and `jarsigner -verify` completed successfully, the AAB certificate matched the APK. Jarsigner issued warnings about self-signed certificate, missing timestamp, and reading archive via `JarInputStream`. `mapping.txt` matched byte-by-byte with R8 mapping inside AAB. |
Certificate of Publication `CN=TrainChat`, SHA-256 `57924ea72ad0e2a935d0d7928acc9275f1c3e767f8c0600db5e0418ff1cb7d9d`.
## Historical 2.4.1 matrix and coverage

| Plan Area | What's confirmed and what's left |
|---|---|
| U-01/U-02/U-03 · installation and compatibility | Signed transition 2.4.0 → 2.4.1 and launch on two APIs, instrumentation with fixtures of old formats. The user data update and mixed APK pair remain in R8-01. |
| C-01…C-04 · connection | The two signed APKs confirmed the creation of the room, entry using the code after the camera was rejected, and positive approval. Timeout/cancel, reconnect, real hotspot, camera operation and Wi-Fi switching remain separate scenarios. |
| P-01/P-02 and N-01 · player and background | Instrumentation confirms publishing the MediaSession, releasing resources, and turning Home. Play/pause/seek of two clients, rotation directly in the player, system quick response and lock screen require separate results. |
| M-01 and L-01 · chat and long session | Text exchange in both directions is confirmed on two signed APKs. Unit and instrumentation cover chat operations, isolation, and history storage on the device. Photo sharing, reactions, and edits were not tested in this two-client run. The long run with memory and delivery metrics remains in R8-01/06. |
The review did not cover physical devices, OEM settings, TalkBack, hardware performance metrics, or Google Play submissions. The status of open lines and criteria for the next release are set out in [the current release decision and handoff](../../PLAN.md#5-release-decision-and-handoff).

## R8-01 and R8-06 acceptance automation

`tools/release_matrix.py` writes a per-row report for one candidate SHA. Clean install, permission and connection checks, chat, player and SystemUI scenarios use the release APK. Upgrade runs use the released 2.4.1 and 2.3.3 APKs and attach their own data-preservation reports. Debug instrumentation supplies QR rendering and large-history storage measurements. [Run commands](../../RELEASE.md#2-publication)

The rendered synthetic QR code decoded to the original pairing payload on both API 31 and API 36 in debug instrumentation. The signed run exercised the denied-camera fallback and room-code entry. [QR instrumentation](../../app/src/androidTest/java/dev/trainchat/PairingQrAcceptanceTest.kt)

### L-01 large-history storage measurements

**Signed 2.4.2 soak.** On API 31 (host) and API 36 (guest), the local signed APK ran for 1,819.91 seconds. All 14 control messages arrived. No app crash or ANR appeared in the event log, and both app PIDs stayed stable throughout the soak. Sampled peak PSS was 70.81 MiB on the host and 41.51 MiB on the guest. Both devices displayed the same photo and caption after their app processes restarted. The original UI assertion clipped the caption under the chat viewport. A follow-up read on the restarted processes verified it, and the runner now scrolls within the chat list. Local evidence is in `dist/2.4.2-matrix-soak-verified.json`.

The storage instrumentation wrote a synthetic encrypted room history and opened it in a fresh store instance. One in ten messages carried a synthetic JPEG. Successful reads compared all reopened messages with the input. PSS is sampled for the instrumented process and includes test overhead. Times include emulator and host load. [Instrumentation](../../app/src/androidTest/java/dev/trainchat/data/LargeHistoryMeasurementTest.kt)

| API | Messages / photos | Encrypted MiB | Write s | Read s | Sampled read peak PSS MiB | Read outcome |
|---|---:|---:|---:|---:|---:|---|
| 31 | 1,000 / 100 | 9.74 | 3.97 | 4.94 | 242.1 | All messages matched |
| 31 | 2,500 / 250 | 24.36 | 13.80 | 12.35 | 279.6 | All messages matched |
| 31 | 5,000 / 500 | 48.73 | 44.85 | 41.02 | 279.8 | Java heap exhausted |
| 36 | 1,000 / 100 | 9.73 | 3.35 | 2.68 | 203.3 | All messages matched |
| 36 | 2,500 / 250 | 24.34 | 12.65 | 13.09 | 290.2 | All messages matched |
| 36 | 5,000 / 500 | 48.68 | 59.52 | 139.95 | 331.3 | Java heap exhausted |

The 64 MiB comparison budget covers the encrypted file size only. Both AVDs exhausted the heap below that file budget. Retain existing user data and require a history-preserving migration when replacing the storage format. The soak and storage measurements describe separate workloads and are recorded together in L-01. Local raw storage evidence is in `dist/2.4.2-matrix-functional.json` under `rows.L-01.checks.large_history`.
