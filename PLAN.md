# BLE branch plan

[PR #24](https://github.com/LastBan-D/TrainChat/pull/24) tracks the experimental BLE transport. [Baseline checks](docs/ble-architecture.md#evidence) cover unit tests and separate instrumentation jobs.

1. Establish [two-AVD discovery and secure L2CAP](docs/ble-emulators.md) on API 36. Record evidence at each stage.
2. Verify chat, media controls during photo transfer, lifecycle and recovery. Repeat with API 31 and API 36 in both roles.
3. Preserve encrypted history across the transport boundary. Seed on the matching old build, update both peers and reconnect using BLE. Record any mixed-transport stage that cannot run.
4. Track [hardware and energy measurements](docs/ble-checks.md) separately when phones become available.

# Release status and historical plan

The release milestones and Wi-Fi matrices below describe earlier builds. They do not establish BLE readiness.

**Current status (2026-12-29)** TrainChat 2.4.4 (42) is the latest published stable release. TrainChat 2.4.5 (43) is being prepared from the current `master` base. The signed build record, upgrade evidence, API 31/36 acceptance matrix, hosted required checks, and pre-tag manifest apply to this release. Branch protection requires a pull request to `master`; do not push the release commit directly to the protected branch.

Use the [2.4.5 release notes](docs/releases/2.4.5.md) for user-facing changes and [RELEASE.md](RELEASE.md#current-release-checklist) for the short current workflow. The plan below documents earlier review findings and decisions; its 2.4.2 examples and owner exceptions are historical records, not current release instructions.

# TrainChat 2.4.2 final bug-fix release plan

**Release scope: 2.4.2 (previous owner decision 2026-12-23: R-03 removed from scope and HOLD lifted; hosted CI, Dependency Review and CodeQL Kotlin analysis are recommended post-release checks for 2.4.2, not 2.4.2 release blockers, and remain gates for future releases).** TrainChat 2.4.2 (38) is the final planned bug-fix update, distributed through GitHub Releases. The supported use case is two people on Android 12 or later using local copies of the same video and chat over shared Wi-Fi. The published upgrade baseline is [TrainChat 2.4.1 (37)](https://github.com/LastBan-D/TrainChat/releases/tag/v2.4.1). Test on one integrated commit and publish the exact accepted production APK. The [follow-up review](docs/reviews/2026-12-22-follow-up-review.md) records the findings carried forward from the prior review.

This plan follows the existing repository's English documentation and preserves its release matrix. The review pass changes this file only. Implementation runs sections 0–5, followed by the GitHub publication and closure in section 6 once authorized. Release scope is bug fixes and verification. Use disposable API 31/36 emulators. Record any confirmed defect found in a supported flow with its reproduction, impact, fix and test. Close all confirmed defects unless the owner explicitly accepts a documented minor limitation. Reproducible crashes, data loss, broken upgrades, failures of the supported two-person flow and unresolved release verification hold publication. If one gate is blocked, continue independent checks and retain the evidence.

## 0. Carry the candidate into an integration checkout

1. Read [AGENTS.md](AGENTS.md), the [implementation handoff](docs/reviews/2026-12-22-implementation-handoff.md), [SETUP.md](SETUP.md), [RELEASE.md](RELEASE.md), and the [follow-up review](docs/reviews/2026-12-22-follow-up-review.md). Record `git status --short --branch`, `git log -5 --oneline`, `git diff --stat`, `git diff --cached --stat`, and `git ls-files --others --exclude-standard`. Inspect the patch, including staged deletions and untracked source, tests, and docs. At review time the source was a dirty `release/2.4.1` at `248811d`. The read-only remote check returned `master` at `166310f`, `release/2.4.1` at `79a2862` and no `v2.4.2` tag. The four intervening commits include the 2.4.1 publication record and a merge from master. Review [PR #12](https://github.com/LastBan-D/TrainChat/pull/12) and the separate consolidation [PR #3](https://github.com/LastBan-D/TrainChat/pull/3) for overlap. Refresh both refs at integration, carry forward already published release history, and record the actual target and base. Review the open dependency PRs [#10](https://github.com/LastBan-D/TrainChat/pull/10) and [#11](https://github.com/LastBan-D/TrainChat/pull/11) against the release scope. Include a dependency change only with a documented need and rerun the dependent gates if one is included.
2. Historical snapshot only — these worktrees and commit no longer exist in the current development environment. Keep the original working tree and index intact. Resume from the existing clean worktree `C:/Dev/TrainChat-integration`, branch `integration/2.4.2`, at `41cfcff8688dbe5992035cec0c2557e220fa9a78` at review time. It is 14 commits ahead of `79a2862` and includes the released 2.4.1 records. `C:/Dev/TrainChat-pr12` is a detached copy of `79a2862`. Compare changes per path against the original candidate and latest target, paying attention to the 2.4.1 notes, English screenshots, notification changes, locks, verification metadata and the new tests. Transfer only confirmed omissions and the revised plan. Keep existing integration commits and evidence. Exclude build outputs and secrets from Git.
3. Create an ignored `dist/acceptance/<run-id>/` for each attempt. Record source SHA, dirty or clean state, toolchain versions, exact commands, exit codes, artifact paths, byte counts and SHA-256. Keep first failures. Re-run a targeted check after diagnosing a transient failure or making a fix. Keep room codes, QR payloads, local identities, credentials, signing files and private content out of shared logs.
4. Establish a fresh baseline with the commands below. Set `JAVA_HOME` to Temurin 21, using `%USERPROFILE%/.jdks/temurin-21` if installed, and resolve the SDK from the checkout's ignored `local.properties`. Use the checked-in wrapper and SDK Platform 37.1, Build Tools 37.0.0, Platform Tools, and Python 3.11+. Save the test and lint reports with the run. Compare lint warnings by issue and source site against the current integration baseline of 58 warnings and 5 hints. Any unresolved lint error blocks integrated acceptance.

```powershell
.\gradlew.bat :app:createDebugUnitTestCoverageReport --no-configuration-cache
python tools/check_coverage.py app/build/reports/coverage/test/debug/report.xml --by-package --minimum-line-coverage 80 --minimum-branch-coverage 80 --minimum-instruction-coverage 80 --minimum-method-coverage 80 --minimum-class-coverage 80 --minimum-complexity-coverage 80
python -m unittest discover -s tools
python tools/check_locales.py
.\gradlew.bat :app:lintDebug --no-configuration-cache
.\gradlew.bat :app:ktlintCheck --no-configuration-cache
.\gradlew.bat :app:detekt --no-configuration-cache
.\gradlew.bat :app:assembleDebug :app:assembleDebugAndroidTest --no-configuration-cache
```

**Exit criteria.** The integration diff accounts for all candidate changes. The test baseline and any environment blockers have reproducible records. The original workspace is recoverable.

## 1. Close application findings and verify integrated fixes

Complete the focused regression for each change before the full suite. Use the existing repository APIs and preserve released history formats and 2.4.x wire compatibility. Items 1–3 below describe earlier findings and the required result. The integration branch already contains fixes for them. Start from the implementation and existing tests, and reopen an item only if an observation fails or leaves a listed case uncovered.

1. **P1 · Verify media preparation and readiness outside Player.** Commit `89b5ee5` moved preparation to the app-owned `MediaPreparationCoordinator` and waits for `STATE_READY` on the current player/item. In a paired session replace content while paused and while playing, with Player open and from Library/Chat. With Player open, require a newly rendered frame. Away from the screen, require the new media item and expected position/control state on both peers. Verify a fresh anchor when matching resumes, callbacks from a retired player have no effect, and solo resume, error/retry, rotation, SystemUI Stop/Play and metadata-only rename work.
2. **P2 · Verify fingerprint validity and SAF selection.** Commit `d8d6e88` revalidates the fingerprint at restore and binds thumbnails to content changes. Exercise a controlled provider with equal-length replacement at one URI, unchanged provider metadata and process restart. Require compatibility to stay off while verification is pending, then verify the actual changed content and thumbnail. Exercise a late probe after A→B→A, granting an inaccessible row again, and a picker failure after a usable prior selection. Retained entries preserve grants and a label-only change preserves position and cached content. Item 6 covers the remaining grant disposal question.
3. **P2 · Verify idempotent delivery after an interrupted send.** Commit `6634259` adds a durable-record acknowledgement on retry and `ChatInterruptedSendTest`. Run the paired transport regression for text and completed photos when the first delivery is stored before the sender receives its receipt. Require one recipient item and recovered sender status. Check storage failure, incomplete photo, delayed receipt after `Read` and terminal disconnect boundaries where the existing test coverage permits. Add focused regression coverage for any of these cases that the current tests miss.
4. **P2 · History resource use.** The integrated code includes the suspending room switch, revision checks for old pages, targeted warm disk writes, pending read boundaries and monotonic send completion. Re-run `PagedChatRepositoryTest` and the released migration tests. Use `LargeHistoryMeasurementTest` for policy and `HistoryDiagnosticsMeasurementTest` for warm/cold writes and A→B→A. Extend diagnostics to repeatedly load older pages with real synthetic attachments through both chat surfaces at 5,000 records. Record sampled PSS, retained photo bytes and loaded-page behavior. If the run hits OOM, policy limits, or unusable scrolling, bound decoded/materialized data while preserving paging in both directions, anchors, focused replies, search over loaded records and page reload. When measurements pass, document cold index cost, full-list CPU work and remaining memory scaling.
5. **Regression confirmation.** Exercise pending history recovery and source preservation on I/O failure, stale notifications in both phases, genuine reconnect to the same room and RU/EN fallback labels. Keep the corrected establishment failure counter. Add a focused test only where a current regression case is missing. Check release notes and privacy/retention claims against the implementation before freezing the integration SHA. The previously identified `UseKtx` warning was fixed on the integrated branch.
6. **P2 · Preserve access to the selected document while the player still needs it.** Source finding requiring a provider regression on the integrated branch. The library drops persisted grants centrally in [commitMovies](app/src/main/java/dev/trainchat/media/MediaLibraryStore.kt#L206) on any removed URI. A selected SAF URI can leave the list through deduplication or eviction while the active selection still refers to it. Coordinate grant disposal with both consumers and recheck ownership at disposal. Test a selected SAF-only item across eviction/deduplication, rotation and process restart. Verify a removed URI is released after its last owner is gone, selecting the same URI during disposal retains access, and an inaccessible row can be recovered by granting it again.
7. **P3 · Handle malformed version numbers in manual update checks.** The compiled [GithubReleaseChecker](app/src/main/java/dev/trainchat/update/GithubReleaseChecker.kt) parsed `2.4.1` and threw `NumberFormatException` for `2147483648.0.0` in a focused JVM probe. The current-version parse and the parse of an injected latest release are outside the loader error handling. Use checked conversion so malformed versions reach the existing invalid-response state. Test overflow for each component on both sides, equal/newer/older versions, and the fallback for 403/429 or offline use. Verify 2.4.1 reports the published 2.4.2 once the release is available and that 2.4.2 reports up to date from the same feed.

**Exit criteria.** Focused regressions and full JVM, locale, static and debug assembly checks pass. Every unresolved application finding has user impact and a disposition. A reproduced P1 stays a gate.

## 2. Make signed results independently verifiable

Use [release_acceptance.py](tools/release_acceptance.py), [release_matrix.py](tools/release_matrix.py), [release_report.py](tools/release_report.py), and the corresponding Python tests. Integration commits `4046903` and `a27eed1` implement U-02 role binding and strengthen U-01 and C/P/N/L evidence. Use the expectations below to review those changes and the actual reports. Start with a failing validator regression for each remaining invariant. Add a successful fixture for the intended shape and exercise direct and combined reports. Bump schema if required evidence changes. Prior reports remain diagnostic input.

1. **U-01** Record independent observations for each role in reopen and post-restart phases. Confirm changed PIDs on both devices, the original room identity, two unique seeded texts, rendered attachment content and caption, the expected reaction, a non-default setting and the original recent room. The integrated `check_history` emits `original_room` and finds the caption plus a generic Photo label. `check_upgraded_data` finds a recent-room role label. Strengthen these with an observation that identifies the seeded room and verifies the displayed synthetic picture, then require those observations in the validator. Reopen Settings and Rooms in each phase. Keep deep byte assertions in the same-source debug migration fixture if the signed UI cannot export bytes. Exercise migrated 2.3.3 and each 2.4.1 upgrade order.
2. **U-02** Bind evidence key, declared first role and actual candidate-installed role. Record both installed identities at each mixed exchange and count the exact incoming marker on the recipient after stable delivery. A relabeled guest-first fixture must fail the host-first check. Require both genuine orders and check the legacy flag against its phase.
3. **C-03 / C-04** Record distinct approval attempts, the timeout, and before/after Join PIDs with a safe landing observation. Require those observations in the validator. For reconnect, capture the room identity before and after the network transition, the offline queued marker, automatic delivery once on restored Wi-Fi and resumed synchronization. The integrated C-04 runner keeps the original marker and checks bidirectional delivery, but copies the pre-loss room identifier into the report. Require a post-reconnect observation tied to the same room. A fresh join is a separate scenario.
4. **P-01 / P-02 / N-01** Make UI transitions depend on observed player state. The P-01 replacement flow returns playing, so an unconditional Play lookup in the next scenario can stall. Check actual before/after play, pause and seek on both roles, including a guest command outside Player. For P-02 start each direction with an observable difference in playback or position, watch for at least one full configured sync interval, and record both peers before and after each command. Verify a fresh anchor after matching again. Require distinct first-frame markers after two replacements on each role and active-screen PID change evidence for Player and Chat. Record signed quick-reply delivery and keyguard/media actions separately from the original-PendingIntent debug fixture. Assert known stale actions produce no room write and a fresh action succeeds.
5. **L-01** Seed identifiable photos before the sustained session or track a separate post-soak photo phase explicitly. Record timed bidirectional delivery spread through the soak, PSS and process identity on both roles from start to finish, and crash/ANR evidence covering the session and restart observation window. Replace the integrated matrix's caption-plus-Photo-label result with a content-specific rendering observation for each role after restart, such as a match of distinctive colors in the seeded synthetic image. Require a negative fixture for absent or wrong image content even when the caption survives. Keep per-API storage and legacy workloads independent of the signed soak. Use the default checked-in [policy](tools/acceptance_policy.json) and retain the monotonic timestamps and raw measurements.
6. **Evidence binding** Require the isolated build record and default policy from the final commit. Exercise missing and inconsistent fields, wrong debug pairs, failed phases, incomplete reports, stale/partial build outputs, and a validator-negative plus happy path through `release_manifest.py create`. If troubleshooting requires smaller device runs, add independent component entry points with prerequisites and test that each partial result fails the full gate. Keep a machine-readable verdict per row and distinguish failures superseded by a same-artifact rerun.
7. **Stabilize build-record tests and verify Windows artifact freshness.** The 49-test Python suite and the isolated `test_annotated_tag_binds_candidate_build_record_and_acceptance` reproduced `artifact predates the build record: dist\\gradle.log` on Windows. The fixture writes the log before `before` and rewrites identical bytes afterwards. [Build-record freshness](tools/release_build_record.py#L49) compares wall time with filesystem modification time. Distinguish the fixture race from a production problem by running the isolated builder on a clean Windows checkout. Construct fixture files after the start or set deterministic fixture timestamps relative to the recorded start. If the clean builder also rejects a freshly generated file, fix the isolated build's generation tracking and keep the stale-output regression. Require repeated targeted runs and a full suite pass on Windows, plus hosted Linux coverage. Keep the fresh-directory and content-hash checks.
8. **Close playback and reconnect runner failures before the final long run.** The integration run's matrix reported `missing Watch/Open player`, `missing chat composer` and `missing Return to room`. The branch at `41cfcff` contains navigation and reconnect fixes awaiting a signed rerun. Use small signed runs for C-03/C-04 and P-01/N-01 first. Distinguish missing UI transition, missing active Android media button session and a command that arrives without changing the app. Before P-01, verify a playable clip with H.264 and an AAC audio track, foreground media notification and the active session on each role. The prior video-only, `-no-audio` setup reported `Media button session is null`. Use a real SystemUI media action or a runner action demonstrably routed to the actual media session, with both-role observations. Wait for the correct player/composer state and keep interacting with the visible controls when they auto-hide. A route or expected state failure holds its row. Once these paths pass, run the full matrix including P-02 and M-01 from a fresh pair.

**Exit criteria.** A passing report requires the observations below. Missing or contradictory observations fail, even if a report declares PASS. Python tests pass on the final runner and validator.

## 3. Provision and run disposable AVDs

1. Use `emulator -accel-check` on Windows. Resolve `avdmanager`, `emulator`, `sdkmanager` and `adb` from the SDK in `local.properties`. Install missing Google APIs x86_64 images for API 31 and 36 and record their revisions. For each API use `avdmanager create avd --name <run>-<api> --package "system-images;android-<api>;google_apis;x86_64" --device pixel_6` and answer `no` to the custom-hardware prompt. Check the names and even console ports plus adjacent ADB ports are free.
2. Start both AVDs with `emulator -avd <name> -port <port> -no-window -no-snapshot-load -no-snapshot-save` and select a supported software GPU if necessary. Use English (United States) for the UI runner. Wait up to five minutes for `sys.boot_completed=1` and a successful package-manager query. Unlock screens and disable animations for debug UI tests. Check `adb -s <serial> shell getprop ro.build.version.sdk`, `shell ip -4 addr show wlan0`, and `shell ping -c 2 <peer-ip>` in both directions on AndroidWifi. If paired networking is blocked, investigate emulator versions/acceleration and run standalone checks on each usable AVD. Pass the resolved SDK ADB path with `--adb` to both release runners. Use only explicit test emulator serials.
3. Preserve a blank starting state with an AVD snapshot or fresh disposable AVD creation. Reset only these AVDs before each of the three upgrade runs and the signed matrix. Confirm `pm path dev.trainchat` is absent before each run. Keep debug and signed installs and logs labeled. Shut down the agent's own AVDs with `adb -s <serial> emu kill` after evidence is saved.
4. Provision `ffmpeg` and `ffprobe` at preflight. The existing integration run contains portable FFmpeg 9.1 under its ignored `tools/ffmpeg/` and a `bundletool-all.jar`. Resolve and record these binaries and validate H.264/AAC support before using them. If unavailable, provision verified versioned distributions and continue independent checks while dependent media rows wait.
5. Generate two 65-second clips and one visible image. Use audio-bearing videos for SystemUI media routing and allow working AVD audio for that scenario. Record fixture hashes and codec/duration evidence. Transfer the exact shared clip to both emulators when matching playback. For same-URI replacement tests create a separate controlled provider fixture with equal-length playable bytes and deliberately unchanged metadata.

```powershell
# Set these to the resolved executables and the current run's fixture directory.
& $ffmpeg -nostdin -f lavfi -i "testsrc2=size=480x270:rate=30" -f lavfi -i "sine=frequency=440:sample_rate=48000" -t 65 -c:v libx264 -pix_fmt yuv420p -c:a aac -af volume=0.05 -movflags +faststart "$fixtures/shared-video.mp4"
& $ffmpeg -nostdin -f lavfi -i "smptebars=size=480x270:rate=30" -f lavfi -i "sine=frequency=660:sample_rate=48000" -t 65 -c:v libx264 -pix_fmt yuv420p -c:a aac -af volume=0.05 -movflags +faststart "$fixtures/different-video.mp4"
& $ffmpeg -nostdin -f lavfi -i "color=c=orange:s=256x256" -frames:v 1 -threads 1 "$fixtures/acceptance-photo.png"
& $ffprobe -v error -show_streams -show_format -of json "$fixtures/shared-video.mp4"
& $ffprobe -v error -show_streams -show_format -of json "$fixtures/different-video.mp4"
Get-ChildItem -LiteralPath $fixtures -File | Get-FileHash -Algorithm SHA256
```

6. Install the matching debug app and test APKs on each API. Run `adb -s <serial> shell am instrument -w -r dev.trainchat.debug.test/androidx.test.runner.AndroidJUnitRunner`. Require shell success, test summary and terminal instrumentation code. Run `LargeHistoryMeasurementTest` and validate raw bundles with `python tools/check_l01_instrumentation.py --log <log> --api <31-or-36> --output <json>`. Run `tools/process_death_smoke.py` on both APIs and keep the Home evidence separate. For the stale notification test, use `-e replyPhase capture -e class dev.trainchat.notify.NotificationStaleReplyTest#capturePreviousProcess`, force-stop `dev.trainchat.debug`, then use `-e replyPhase verify -e class dev.trainchat.notify.NotificationStaleReplyTest#staleRoomAndProcessActionsAreRejectedAndNewReplyStillWorks` with the same runner. Require `OK (1 test)`, a `trainchat_notification_stale` bundle and distinct PIDs. A general suite's assumption skip does not stand for either dedicated invocation.

## 4. Verify the integrated candidate

1. Run the entire baseline on the clean integrated checkout and repeat debug AVD instrumentation after application or tooling changes. Require zero JVM or Python failures, no unexpected skips, all six JaCoCo counters ≥80%, locale parity, zero lint errors, no new lint/ktlint/detekt findings, and successful debug builds. Save lint results, JUnit XML, JaCoCo XML, raw instrumentation, and storage measurements. For the current 2.4.2 candidate the latest device instrumentation/upgrade probes were collected on earlier commits; see the device-evidence caveat in item 4 below.
2. **Hosted CI (future releases; recommended post-release for 2.4.2).** Use existing GitHub access for PR and final branch checks only within the repository permissions available to the agent. Record PR Dependency Review and the PR check SHA. For future releases, the intended final `master` SHA requires hosted build, instrumentation on 31 and 36, and successful CodeQL analysis with Kotlin extraction. Kotlin 2.4.21 is already pinned and the workflow uses a manual debug build. Use authenticated tooling or hosted run URLs when available. If access, branch protection, runner availability or Kotlin extraction blocks this gate, preserve the exact status and continue local work. Draft and diagnostic SHAs do not satisfy the future-release hosted gate. For 2.4.2, under the owner decision of 2026-12-23 removing R-03 and lifting HOLD, hosted build, instrumentation, Dependency Review and CodeQL Kotlin analysis are recommended post-release checks, not release blockers; record any available results without making them a condition for the 2.4.2 tag.
3. Freeze tracked documentation with the integration changes before the final build. From the clean SHA, build APK/AAB/mapping and the debug APK pair in a new run dir with `release_build_record.py build` as shown in [release preparation](RELEASE.md#0-preparation). Use the existing production signing configuration outside the repository. Verify APK certificate, version, package and manifest with the release script. Verify the AAB with `bundletool validate` and `jarsigner -verify`, confirm the production signer and mapping, and hash the outputs. A temporary-key build provides R8 and launch diagnostics when production signing is blocked.
4. Verify the saved production 2.4.1/37 and 2.3.3/35 APKs against their recorded releases and the baseline identities in `tools/release_report.py`. If missing, retrieve the release assets and verify before installing. Use the three [upgrade commands and full matrix invocation](RELEASE.md#2-publication), adapting output and artifact paths to the run directory and passing `--adb`. Run 2.4.1 guest-first, 2.4.1 host-first and 2.3.3 legacy on fresh states, then run all 12 rows and the full signed L-01 soak on the same APK and same-source debug pair. Record fixture hashes and keep each role pinned to its API within the report. Validate with the repository policy. Rebuild and re-evaluate evidence when source or APK identity changes. **Device-evidence caveat (2026-12-24):** the latest device instrumentation, upgrade and soak probes for the current 2.4.2 candidate were collected on earlier commits, not on the final integrated HEAD; the local READY confirmation covers JVM, Python and static checks. Repeat the device checks on the final tag commit before claiming device evidence for that SHA; they remain required for the 2.4.2 release decision unless the owner records an explicit limitation.

### Release matrix

| Row | Required observed result |
| --- | --- |
| U-01 | Both upgrade orders and legacy migration. Both roles retain the original room, both seeded texts, photo and caption, reaction, setting and recent room on reopen and after distinct process restart. |
| U-02 | Each mixed upgrade phase has the expected baseline/candidate role identities and two unique incoming marker observations. |
| U-03 | Clean signed pair creates and joins a shared-network room with approval and exchanges text in both directions. |
| C-01 | Wrong room code fails and valid retry succeeds on signed APK. Synthetic QR renders and decodes on debug at both APIs. |
| C-02 | Wi-Fi permission denial blocks room creation/join and grant recovers. Camera denial permits manual code entry and the AVD fixture exercises the grant UI. |
| C-03 | Host rejects or dismisses a join. A distinct retry times out, a later join succeeds, and Join lands safely after verified PID change. |
| C-04 | Guest Wi-Fi loss queues a marker. Restoring Wi-Fi reconnects to the same room, delivers the marker once and resumes playback sync. |
| P-01 | Both roles exercise play, pause and seek. Fullscreen, rotation and return work. Two SystemUI Stop/Play replacements render distinct new first frames on each role. Player process restart is verified. |
| P-02 | Local controls work with different clips and controls or periodic sync from either peer leave the other video unaffected. Matching recovers through a fresh anchor. |
| M-01 | Chat from Player exercises text, reply, reaction, edit, delete, read/delivery, captioned photo and return to Player on the paired path. Active Chat process restart is verified. |
| N-01 | Signed notification privacy under keyguard, fresh navigation/quick reply and synchronized media controls. Original stale-room and stale-process actions and a fresh positive action pass in debug on both APIs. |
| L-01 | ≥1,800 seconds signed soak, distributed two-way exchanges, PSS/PID cadence, crash/ANR results and photo recovery on both roles. Six debug size/API workloads and both legacy formats per API pass policy. |

## 5. Release decision and handoff

1. **Finish the documentation before the release build.** Make the following edits during implementation. Audit relative links and anchors after edits, validate sample commands against their actual paths and flags, and separate historical evidence from the results for the final commit.

   | Document | Required work and verification |
   | --- | --- |
   | [README.md](README.md) | Keep the installation link on the already published release until 2.4.2 is available, or link to GitHub's latest-release page and write the version-specific status in the release notes. Distinguish currently published behavior from candidate history/SAF/player behavior, then describe the verified fixes and limitations for 2.4.2. Explain installation over 2.4.1 using the same signer, with both peers on compatible versions and the same local video. |
   | [2.4.2 release notes](docs/releases/2.4.2.md) and [CHANGELOG.md](CHANGELOG.md) | Remove claims of completed same-URI replacement and phase-complete acceptance until those tests pass. State explicitly which source formats were migrated on signed upgrades and which were covered by debug fixtures. Confirm the implemented history page and cache sizes against code and measurements. Add the final fixes, migration/compatibility, APK identity and test boundaries. Keep the candidate READY status (R-03 excluded, owner decision 2026-12-23) distinct from the published-release description. |
   | [RELEASE.md](RELEASE.md) and [SETUP.md](SETUP.md) | Align APK, AAB, mapping, fixture and report paths with the actual runner. The manifest verifier expects 17 Android permissions (including Media3's `WAKE_LOCK`) plus one app-specific signature permission, minSdk 31 and targetSdk 36. Windows instructions should list the resolved JDK/SDK paths, Git Bash dependency for the shell verifier, and an installed FFmpeg/ffprobe with a working H.264 encoder. Use GitHub as the release destination. Keep the AAB and mapping in the local archive. |
   | [CONTRIBUTING.md](CONTRIBUTING.md) and [GitHub description draft](docs/github-about.md) | Match CI jobs and checks to the workflows and monitored refs. Replace open-ended development and feature-request expectations with the project's final maintenance status. |
   | [SECURITY.md](SECURITY.md) | Replace the current 7-day acknowledgement and next-patch commitment with a policy the owner can sustain after this release. Keep a private reporting route only if it will be monitored. |
   | [Privacy and retention notes](docs/privacy/data-safety-2.4.2.md) | Check what the app stores, when pending/staging data are cleared, QR/notification data handling and the on-demand GitHub version lookup. Identify the document as historical preparation for Play if retained. |

2. Audit the supported flows beyond the 12-row script where needed. On the final build check both RU/EN, return from fullscreen and system Back, rotation, a large font setting, TalkBack labels/focus where available, and camera/notification/media access denial and recovery. Confirm ordinary text, captioned photos, navigation and solo video without Internet access. For 2.4.0 confirm interoperability and its history format using the retained published artifact or an existing equivalent regression with an explicit coverage record. Keep the main 2.4.1 host-first and guest-first checks and the separate 2.3.3 migration. If physical phones are available, smoke-test router/hotspot joining, camera QR and background/lock-screen behavior. Record the device coverage and any accepted limitation with the release decision.
3. **Future releases (R-03 gate):** use the `release_manifest.py create` call from the [pre-tag procedure](RELEASE.md#future-releases-manifestbuild-recordmatrix-gate). Save its output into the run directory only after a zero exit status. Check the acceptance, build record, manifest source SHA and artifact hashes agree. Record the actual certificate check and hosted runs alongside it. For 2.4.2 the owner removed R-03 on 2026-12-23: skip the build record, signed acceptance matrix and manifest, and follow the [2.4.2-only tag procedure](RELEASE.md#242-only-tag-procedure-r-03-excluded-owner-decision-2026-12-23) with a plain annotated tag recording source commit, version, certificate and APK/AAB/mapping hashes.
4. Record **READY FOR PUBLICATION** only after verified clean integration, production APK/AAB and mapping, all 12 rows including the full soak, hosted checks on the required refs and closure of release-blocking findings (future-release criteria). Record confirmed issues with their fix and evidence or the owner's acceptance of a specific minor limitation. Otherwise record **HOLD** with each missing, failed or mismatched gate and its recovery step. For 2.4.2 the owner removed R-03 and lifted HOLD on 2026-12-23; local verification and documented limitations satisfy the READY decision, while hosted CI/CodeQL and the excluded build-record/signed-matrix/manifest checks are recommended post-release checks and not 2.4.2 blockers. See the owner decision at the end of this file.
5. Deliver the run directory, build/matrix/manifest paths, source SHA, artifact and fixture hashes, commands and exit codes, test/lint summaries, CI links, known limitations and the first failing observation for each open row. Keep final run status in the evidence directory or PR/check report so the tested SHA remains attributable.

## 6. Publish on GitHub and close development

1. Obtain the owner's authorization to publish after READY. Verify that remote `v2.4.2` and the corresponding release are absent, the annotated tag points to the exact accepted `master` SHA, its annotation contains the verified manifest (future releases) or the plain source/version/certificate/artifact-hash record from the 2.4.2 exception, and the intended asset's SHA-256 matches. `release_manifest.py verify-tag` accepts the plain 2.4.2 annotation only for 2.4.2 (it checks source commit, version/versionCode, certificate, APK SHA-256/bytes and the AAB/mapping record); future releases still require the JSON manifest. Follow [RELEASE.md](RELEASE.md#tag-the-accepted-build) to verify locally, push the tag and wait for the successful tag build. Prepare the release as a draft with the release notes and the accepted `TrainChat-2.4.2-release.apk`. Check the draft version, asset name, file size and hash, then publish as the latest stable release.
2. Wait for the GitHub `verify-published-apk` job; for 2.4.2 it validates the plain tag annotation (commit, version, certificate, APK SHA-256/bytes) and the published APK signature/contents through `release_manifest.py verify-tag` and `verify-release-apk.sh`. Download the public asset to a fresh directory, verify its hash and production signer, and install it over the published 2.4.1 on a disposable device. Confirm launch, the seeded recent room and history, and a short exchange and playback smoke on the accepted pair. Check the public release page, notes, latest-release entry and the in-app version check when GitHub is reachable. If GitHub's API rate-limits the request, verify the app's unavailable state and rerun the latest check when the service is available. If validation fails before publication, keep the draft unpublished. If it fails after publication, record the exact problem and ask the owner to decide how to handle availability. Preserve existing published tag and APK identities.
3. Announce in the release notes and README that 2.4.2 is the final planned update, active development ends and users should expect no further routine fixes. Record the public release URL, verification workflow URL, source SHA, installer SHA-256 and migration instructions. If a docs-only update is needed after publication, leave the release tag on the tested commit. Resolve overlapping release and docs PRs and outstanding dependency PRs according to their recorded disposition. Archiving the GitHub repository is an owner choice after the published checks and final documentation are complete.
4. Preserve the final signed APK/AAB, R8 mapping, annotated tag manifest, build record, acceptance reports, baseline APKs and CI links in the release archive. Keep the production key and credentials in their existing protected storage. Completion means the public APK matches the accepted artifact, the public install smoke passes and the final documentation describes the actual support status.

## Review evidence for the current working tree

> **Historical review evidence (before the 2026-12-23 owner decision).** Hosted-check and pre-tag manifest requirements stated in this section are future-release gates; for 2.4.2 hosted checks are recommended post-release and the tag uses the simplified exception in [RELEASE.md](RELEASE.md#242-only-tag-procedure-r-03-excluded-owner-decision-2026-12-23). See the owner decision at the end of this file.

The review compared the dirty candidate based on `248811d` with the clean local integration at `41cfcff`. The latter is the baseline to carry forward. The public tracker showed no open issues and the latest published release was 2.4.1. CI and Dependency Review were green for an earlier PR #12 run. CodeQL failed for that PR and the scheduled master run. The public summaries give job status, and access to the failing job logs is needed to diagnose the hosted failure. The eventual release SHA still needs its own hosted results. [Issues](https://github.com/LastBan-D/TrainChat/issues) · [PR CodeQL run](https://github.com/LastBan-D/TrainChat/actions/runs/50631637992) · [Master CodeQL run](https://github.com/LastBan-D/TrainChat/actions/runs/50809171197)

Review output is under ignored `dist/final-plan-review/`. The original integration run and its `RUN-SUMMARY.md` live in `C:/Dev/TrainChat-integration/dist/acceptance/2026-12-22-release-run/`. The signing identities of the local 2.4.1/37, 2.4.0/36 and 2.3.3/35 baseline APKs match the production certificate. Relative links and section anchors passed the automated check for top-level docs, release notes, the current privacy note and the GitHub description draft.

- **Local workspace baseline.** Fresh JVM/Robolectric: 581 tests in 82 suites, 0 failed/errors/skipped, 34.78% line coverage. Python: 48/49 initially, 49/49 on repeat. The build-record timestamp failure reproduced once in 12 isolated attempts. Locale parity, lint, ktlint, detekt and both APK assemblies passed. Lint counted 0 errors, 59 warnings and 5 hints.
- **Fresh emulator runs against the workspace debug artifacts.** API 31 and 36 each reported `OK (28 tests)` and terminal code `-1`. The intentional phase-specific test was verified separately through notification capture and verification, with distinct PIDs (7507→7558 and 5331→5372). Home process-death smoke passed on both APIs. The storage checker expects a dedicated two-test log and rejects the full-suite summary. The archived dedicated logs from integration separately passed storage and migration policy for both APIs in this review. AndroidWifi reported 2/2 pings each way.
- **Integration baseline.** Gradle passed with incremental/cached tasks permitted. The JVM result contains 597 tests in 85 suites, 0 failed/errors/skipped, 34.92% line coverage, lint 0 errors/58 warnings/5 hints, and successful ktlint, detekt and debug assemblies. Python passed 54 tests and locale parity passed. The build-record timestamp code is shared with the workspace, so the intermittent failure remains open despite this passing run.
- **Integrated production artifacts.** Rechecked the isolated APK for `41cfcff` with the repository script. SHA-256 `d7ae92a6ea55d24c76e58ec386b110307552265226a73b6c5d1d3507b94c241a`, 6,992,915 bytes, version 2.4.2/38 and expected signer. Rechecked the same-build AAB with `bundletool validate` and confirmed its signer. The APK, AAB, mapping and archived debug pair match their build-record sizes and hashes. The integration run's portable FFmpeg generated a 65-second H.264/AAC clip with the documented command. The shell blocked a separate temporary-key diagnostic build in the dirty checkout before launch. Artifact verification used the existing isolated production build on the clean integration.
- **Signed guest-first review run.** With the verified `41cfcff` APK and published 2.4.1 baseline, the API 31 host and API 36 guest passed the existing upgrade runner and its three-phase validation. Mixed exchange delivered each incoming marker exactly once. After both peers upgraded, the runner observed saved state on reopen and after process restart (host 9412→10576, guest 6953→7813). It reported text, photo entry/caption, reaction, setting and recent room on both peers. The image-content and room-identity coverage gaps in section 2 still apply. The inputs and phase records are in `dist/final-plan-review/integration-upgrade-guest.json`.
- **Remaining release evidence.** The integration run's signed host-first and guest-first 2.4.1 upgrades and separate 2.3.3 migration passed on earlier artifact `efbe9a94…` from `5fc34b5`. Its signed matrix was incomplete and the 30-minute signed soak was never completed. Repeat all upgrade and matrix tests on the selected final APK after the remaining fixes and integration into master, and obtain the hosted checks and pre-tag manifest, as future-release gates (recommended post-release for 2.4.2; excluded from the 2.4.2 tag by the owner decision below). Physical/OEM devices, a real router/hotspot, camera QR and hands-on TalkBack were outside this review's device coverage.

## Current remediation state (2026-12-23)

**Release status: HOLD at the start of this pass** (lifted by the owner decision below). The working tree on `integration/2.4.2` carries the remediation described in [the 2026-12-23 review](docs/reviews/2026-12-23-242-review-remediation.md).
This pass tightened the evidence contract to report schema 6:

- P-01/N-01 seek evidence records the observed playback state of both roles before and after the
  command plus two idle position samples; a constant or natural playback cannot satisfy it.
- M-01 requires an observed Delivered label before the peer opens Chat and an observed Read label
  afterwards, in both directions, and the validator rejects missing confirmations.
- N-01 privacy evidence must identify the TrainChat SystemUI notification row by its key, app label
  and public text, and must record restored keyguard/notification settings; an arbitrary SystemUI
  element or a missing card is incomplete, not a pass.
- Staging registration happens before the directory is visible to a concurrent cleanup, only
  canonical v4 UUID staging names are treated as app-owned, and concurrent regression tests cover
  both invariants.

Local checks on the current tree: JVM/Robolectric 659 tests in 87 suites with 0 failures/errors/skips,
JaCoCo line coverage 35.26%, Python 95 tests, locale parity, lint 0 errors, ktlint, detekt, and debug
plus androidTest assembly.

Later device pass on top of `8f3855908f7aab6df436535410bc0ddb23bf48ad` (candidate APK, not the final
production build): the M-01 probe passed with observed Delivered (`✓✓`) before the peer opened Chat
and observed Read (`✓✓ read`) afterwards in both directions, plus edit, reaction, reply, delete,
photo, return to video and process-death recovery. The C-04 probe passed end to end: guest Wi-Fi
loss, the offline marker queued as «not sent», automatic reconnect to the same room, single delivery
of the queued marker and playback resynchronization. Reaching that result required fixing the guest
connector, which forgot the host address from the room code after three failed attempts and then
depended on UDP discovery alone; it now retries the payload address before discovery. The runner
also binds a repeated marker to its last bubble, requires the full Chat (not the player dock) before
expecting a read receipt, clears the edit composer verifiably, and uses single-dump navigation. Probe
and harness changes do not satisfy the final gate by themselves: the three upgrade runs, the full
signed matrix with the 30-minute soak and all debug fixtures still have to run on the production APK
built from one clean agreed commit, followed by the pre-tag manifest. Hosted CI, instrumentation
31/36, CodeQL with Kotlin extraction and Dependency Review on the final SHA were not available in
that environment; under the owner decision below they are recommended post-release checks for
2.4.2, not 2.4.2 release blockers, and remain gates for future releases. No tag or GitHub Release
may be created without the owner's publication authorization. The candidate therefore stayed on HOLD until the owner removed R-03 and lifted HOLD below.

## Owner decision (2026-12-23): R-03 removed, HOLD lifted

The owner explicitly removed finding **R-03** (signed production artifact, build record and signed acceptance matrix) from release scope and lifted **HOLD** after all other findings from the 2026-12-23 independent review were fixed locally. Under the same decision, hosted CI, Dependency Review and CodeQL Kotlin analysis are recommended post-release checks, not 2.4.2 release blockers, and remain gates for future releases. The 2.4.2 tag uses the simplified annotated-tag procedure in [RELEASE.md](RELEASE.md#242-only-tag-procedure-r-03-excluded-owner-decision-2026-12-23) instead of `release_manifest.py create` with a build record and signed acceptance matrix.

Closed in the final tree (with regression tests where applicable):

- **R-01** startup recovery after repeated initialization failure (`StartupRecoveryTest`).
- **R-02** resend queue ownership: returning approved peer receives unacknowledged records, a replacement guest does not; boundary protection remains (`ChatRepositoryTest`).
- **R-04** persisted incomplete-photo state across reopen/pages/pending overlay; no Read receipt for an unseen assembled photo (`PagedChatRepositoryTest`).
- **R-05** duplicate during pending activation preserves stored Read status, attachment and reactions (`PagedChatRepositoryTest`).
- **R-06** notification disconnect actions bind to a per-entry session instance id even for the same room code (`ConnectionManagerTest`).
- **R-07** stored Read receipts are replayed after process restart/outside the loaded page and sender retries `Delivered` records (`PagedChatRepositoryTest`).
- **R-08** reconnect retry/resend wait for publication of the same history generation and merge store plus pending window (`PagedChatRepositoryTest`).
- **R-09** reaction idempotency keys persist with the message; legacy aggregates import compatibly (`ChatRepositoryTest`, `PagedChatRepositoryTest`).
- **R-10** QR and Wi-Fi/hotspot failures use localized resources by failure kind (`LocaleResourcesTest`).
- **R-11** greeting button is single-flight while sending (`ChatGreetingTest`).
- **R-12** clipboard clear timer is bound to the clip instance/token and cancels the previous timer (`SecureUiClipboardTest`).

Historical local run before the six-counter gate on the integrated tree recorded JVM/Robolectric **697/697** tests (0 failed/errors/skipped), Python tools **114/114**, JaCoCo line coverage **35.76%** against the 27% gate, locale parity, lint **0 errors / 60 warnings / 5 hints**, ktlint, detekt, debug APK and androidTest APK builds passed. Release status: **READY** under the owner decision above.

## Full-code review remediation (2026-12-24)

The follow-up independent full-code review (`C:\Users\Roman\Desktop\TrainChat-full-code-review-2026-12-24.md`) raised **F-01–F-54** (4 blockers, 20 major, 30 minor/nit). All were addressed locally in the app code, Python acceptance tools/CI, build configuration and documentation, with focused regression tests: legacy keyless edit/delete rejected; activation/pending persistence race and out-of-window pending mutations fixed atomically; L-01 acceptance rows fail closed and other validator gaps tightened; manual retry queue ownership; legacy read-overlay boundary freeze; migration-fallback mutation guards; cancellation-safe teardown; v5 QR pin rotation; foreground-to-background notifications; session-bound quick reply and notification races; host-clock anchor freshness and audio-interruption pause hold; close-room confirmation; real greeting text; safe auto-match; pinned/notification/UI/accessibility fixes; thumbnail cache invalidation/budget; revision-keyed resume position; full 256-bit signing room binding. Documentation now records the 2.4.2 tag exception, consistent hosted-CI/CodeQL status, 2.4.0/2.4.1 per-room history layout, historical HOLD banners and the data-safety resume records. No tag, push or publication was performed in this pass. Hosted CI, Dependency Review, CodeQL Kotlin analysis and the excluded R-03 build-record/signed-matrix/manifest checks were not part of this local verification and are not 2.4.2 blockers; they remain gates for future releases. No tag or GitHub publication is implied by this status.

## Independent review remediation (2026-12-24, second pass)

This pass fixes the remaining findings of the 2026-12-24 full-code review in protocol/connection,
app code, acceptance tools, CI, Android tests and documentation:

- **G-01 (compat):** `PROTOCOL_VERSION` stays 4. 2.4.2 sends two proofs in `Hello`: the legacy
  `keyProof` in the 32-bit `RoomId.ofPsk` domain (checked by 2.4.1) and `keyProofV2` in the
  256-bit domain over `helloPayloadV2` (including media metadata). When `keyProofV2` is present it
  is mandatory and an invalid value never falls back to legacy. The signing domain is fixed per
  session: 2.4.2↔2.4.2 uses 256-bit, 2.4.0/2.4.1 peers use the legacy 32-bit domain and the
  transport re-signs outgoing local frames in the peer's domain.
- **G-07 (media):** `MessageSession` no longer updates `_peer.media` from `MediaUpdate`/`Welcome`;
  `Welcome` on the HOST role is ignored and `MediaUpdate` is verified in the transport before
  roster/session media changes. Legacy `Hello` media is untrusted (`null` until authenticated
  host `Welcome` or signed `MediaUpdate`). For a peer fixed as legacy (2.4.0/2.4.1, no
  `keyProofV2`), unsigned legacy `MediaUpdate` is accepted only as an advisory frame attributed
  to the authenticated session. `SECURITY.md` is synchronized.
- **G-02/G-09/G-10 (resume):** solo resume positions are keyed by URI, confirmed content
  revision and confirmed content SHA-256; replacing a file at the same URI/revision starts the
  new content from 0 and keeps the old position under the old SHA, a learned revision updates the
  binding without resubmitting, and legacy `resume_<sha256(uri)>` / revision-only / hashCode keys
  migrate or are removed on read/write.
- **G-03/G-04/G-06/G-11/G-22/G-32/G-33/G-34 (chat/storage):** offline messages queued with a
  null recipient are retried automatically within the current session boundary while legacy
  records remain manual; activation re-reads the fresh pending overlay under the state lock and
  keeps `pendingActive` after a failed migration retry; corrupt sharded `manifest.enc` with an
  AEAD bad tag recovers from `.tmp`/quarantines to `.bak`; paged overlays store only a
  delta and preserve chronological order, unread/total counts, stored incomplete photos,
  `loadOlder` tombstones/edits/reactions and authoritative upsert rollback; manifest reads verify
  `roomId`, shard-write failures and staging cleanup are handled, and room binding/deletion
  follow the original room/generation.
- **G-08/G-12/G-13/G-14/G-15/G-16/G-17/G-19/G-20/G-21/G-23/H-01/H-02/H-03:** EOF before Hello
  is a transient handshake failure; host/session lifecycle closes the listening socket, does not
  emit a phantom Leave, releases pre-auth slots on cancellation and serializes channel
  close/handshake; Join no longer reuses the previous room payload; thumbnail invalidation is
  per-URI and cleared on access loss; ChatDock marks visible messages read and shows localized
  photo previews; metadata-insufficient and drift labels are corrected; sync keeps pause holds and
  rejects stale anchors with unknown offsets, publishes the clamped SEEK position and places
  holds only after successful PAUSE; background clipboard clearing covers PSK codes; lint
  warnings dropped from 60 to 55; host pins use the full signing id with legacy fallback; media
  metadata/protocol fields are bounded; timeout classification and documentation are aligned.
- **G-25/G-26 (L-01/N-01 producer↔validator):** `soak()` merges `crash_anr_evidence` with
  `setdefault`, preserving the `restart` window from `finish_soak_history()`; the new round-trip
  test runs the real `soak()+finish_soak_history()` chain on fake devices and validates it.
  `keyguard_privacy_verdict` output for both `title` (public text or redacted placeholder) and
  `app_name_redacted` branches round-trips through the N-01 validator, while negative mutations
  remain rejected.
- **G-27/G-28:** `release_acceptance.py` writes a starter failed report immediately, writes the
  final report atomically and records `started_at`/`source_commit`; `attach_upgrades` checks
  source binding and freshness. `release_matrix.py --combine` with a bad `--source-commit` no
  longer leaves a stale output, and recombining a partial L-01 report with the missing component
  no longer poisons storage with a sticky failure.
- **G-29/G-31:** crash/ANR windows are format/order/duration validated and the package regex
  catches `dev.trainchat.debug`, `dev.trainchat/.MainActivity` and `dev.trainchat:`; policy
  thresholds require integer `minimum_exchanges` and integer keyguard playback states;
  `jar verified.` is matched as a separate status; signer chains are resolved via SignerInfo
  instead of rejecting extra CA certificates; `playback_trace --calibration` uses the calibrated
  verdict for the exit code and bounds the p95 residual; `create_manifest` re-hashes the local
  build log and rejects remote/unhashed artifacts; `check_l01_instrumentation.py --api` allows
  only 31/36 and `--verify` consumes/validates the standalone provenance JSON;
  `Device.window` uses a unique dump path and requires a successful `uiautomator dump`;
  `verify-release-apk.sh` requires `--cert-sha256` for production `CN=TrainChat`.
- **G-05/G-30/G-18/G-24:** `NotificationStaleReplyTest` passes the session instance id, connects a
  loopback guest to reach `Connected`+`isChatReady()`, and safely reads notification actions;
  `LargeHistoryMeasurementTest` records the actual migrated per-room bytes and counts boundary
  PSS readings so `sample_count >= 2` (N-9); `release_manifest.py verify-tag` verifies the plain
  annotated 2.4.2 tag annotation (commit/version/certificate/APK SHA-256 and AAB/mapping lines);
  documentation fixes cover schema 6, `att-`/`chunk-`/`index-` names, the plain tag wording,
  the historical release status, the device-evidence-on-final-HEAD caveat, and the CodeQL
  comment.
- **N-9:** boundary PSS readings are counted in `LargeHistoryMeasurementTest`; the remaining
  device verification of `minimum_phase_samples` on API 31/36 is still to be recorded.

Historical local run before the six-counter gate on this pass recorded JVM/Robolectric **772/772** tests in **100** suites (0 failed/errors/skipped, `--rerun-tasks`), Python tools **129/129**, JaCoCo line coverage **37.10%** against the 27% gate, locale parity, lint **0 errors / 55 warnings / 5 hints**, ktlint, detekt, debug APK and androidTest APK builds passed. Device instrumentation, upgrades, the two-phase N-01 fixture on API 31/36, signed acceptance matrix and 30-minute soak were not rerun on this working tree; those device checks (including the N-9 `minimum_phase_samples` confirmation) remain to be collected on the final tag commit and are not claimed as passed here. Under the owner decision above the R-03 gate remains excluded and hosted CI/CodeQL/Dependency Review remain recommended post-release checks for 2.4.2 and gates for future releases. Release status: **READY** for the local gates completed in this pass; no tag, push or publication was performed.
