# TrainChat release procedure

## BLE branch scope

The BLE work in PR #24 is experimental. The versioned checklist below was written for the original release line. Keep all existing release gates. A CI APK signed with a temporary key is unsuitable for a production upgrade.

- Separate [paired emulator evidence](docs/ble-emulators.md) from independent instrumentation jobs and [hardware measurements](docs/ble-checks.md).
- For migration, create history using the baseline transport. Preserve both installations, upgrade both with matching production signatures and verify history after reopening and restarting. Use shared Wi-Fi only for a baseline that needs it.
- A Wi-Fi-only peer cannot exchange messages with a BLE-only peer. Record such mixed-version requirements as blocked and resolve the acceptance policy before release. Never substitute a different test result for a required row.
- Verify the merged permissions with [the APK verifier](.github/scripts/verify-release-apk.sh) and review [Bluetooth privacy](docs/privacy/ble.md) against the final artifact.

## Current release checklist

Current candidate: **TrainChat 2.4.5 (versionCode 43)**. The latest published stable version is [2.4.4 (42)](https://github.com/LastBan-D/TrainChat/releases/tag/v2.4.4). Release from a clean PR merge to protected `master`; do not push directly to `master` or disable branch protection.

1. Keep signing properties and the production key outside the checkout at `%USERPROFILE%\.trainchat\secrets\`. Verify the configured certificate fingerprint against the prior stable release.
2. Run the required JVM and Python suites, locale check, six-counter coverage gate, lint, ktlint, detekt, debug and instrumentation builds, and release build checks. The coverage and CI commands are listed below.
3. Use disposable API 31 and API 36 AVDs. Run both upgrade orders from 2.4.4, the required pinned legacy baselines, all acceptance matrix rows, and the policy-required 30-minute signed soak on the same candidate commit and APK. Record any environment limitation rather than claiming an unrun check.
4. Create and validate the isolated signed build record and pre-tag manifest from the clean final commit. Tag only the accepted `master` merge commit.
5. Publish `TrainChat-2.4.5-release.apk` with concise notes. Re-download it and compare SHA-256, verify package/version/signature, and confirm the release tag points to the accepted commit. Preserve user data by installing over the existing app.

The detailed commands and acceptance tooling remain below. Version-specific 2.4.2 exceptions and prior decisions are retained as history and do not override this checklist.

The [implementation plan](PLAN.md) records the open work and its release criteria. Run the commands in PowerShell from the repository root. Run Gradle tasks one at a time and check each exit status.

Release from a verified `master` commit after the PR is accepted. Put the tag on that commit.

## Release status

- **Upgrade baseline: 2.4.1 (`versionCode 37`).** Tag `v2.4.1` points to `6aa610a4059c8bb5866b94ab2dd2dd6e214d2953`. [GitHub Release 2.4.1](https://github.com/LastBan-D/TrainChat/releases/tag/v2.4.1)
- **2.4.0 was published:** tag `v2.4.0` at `e0f7b676372311be53feb57d53056a632c7b01e5`, [GitHub Release](https://github.com/LastBan-D/TrainChat/releases/tag/v2.4.0). Tags and Releases are immutable; fixes ship as a new patch.
- **TrainChat 2.4.2 (versionCode 38) follows the owner decision of 2026-12-23, which removed the signed-artifact gate R-03 and lifted HOLD.** Under that decision, the R-03 artifacts (signed production artifact/build record, signed acceptance matrix) and hosted CI, Dependency Review and CodeQL Kotlin analysis are outside the 2.4.2 release blockers: hosted checks are recommended post-release verification and remain gates for future releases. The 2.4.2 tag uses the [2.4.2-only procedure](#242-only-tag-procedure-r-03-excluded-owner-decision-2026-12-23) below instead of `release_manifest.py create`. Review the verified baseline and remediation in the [follow-up review](docs/reviews/2026-12-22-follow-up-review.md), the [2026-12-23 remediation](docs/reviews/2026-12-23-242-review-remediation.md) and the [implementation plan](PLAN.md#owner-decision-2026-12-23-r-03-removed-hold-lifted).
- For future releases, acceptance uses automation under the owner's decision of 2026-12-16: record automated results or verified equivalents for every open U/C/P/M/N/L row in [PLAN.md](PLAN.md#5-release-decision-and-handoff). For 2.4.2, local automated verification is recorded in [PLAN.md](PLAN.md#owner-decision-2026-12-23-r-03-removed-hold-lifted) and the remediation review; the signed acceptance matrix and build record were excluded with R-03, so they are not required for the 2.4.2 tag. Record debug instrumentation, CI smoke, and production APK results separately. The candidate report records limits for physical devices, real Wi-Fi and hotspots, QR cameras, and TalkBack.
- Distribute the APK through GitHub Releases. Retain the AAB and mapping in the local release archive.

## 0. Preparation

- Keep `keystore.properties` and `trainchat-release.jks` outside the project, in `%USERPROFILE%\.trainchat\secrets\` (Windows) or `~/.trainchat/secrets/`. Restrict the directory ACL to its owner. Do not enter the password in a command line, git, logs, or a report.
- Raise the version in `app/build.gradle.kts` (`versionCode`/`versionName`) in a separate commit before the build. Tag `v<version>` only on a verified `master` merge commit.
- The working tree is clean: `git status --short`.
- **For future releases (manifest/build-record gate):** use the isolated build command on the verified clean commit. Only `release_build_record.py build` produces the `isolated-gradle` record with a build log required by `release_manifest.py create`. The two-step `before` and `finish` workflow produces a `manual` record for diagnostics. The isolated command runs Gradle without the build cache, records the log, verifies HEAD and worktree again, and hashes artifacts generated in a new output directory. If the build fails, retain the log and choose a new output name for the retry. For 2.4.2, R-03 is excluded: no build record is required; build the release APK/AAB directly with `.\gradlew.bat :app:assembleRelease :app:bundleRelease` on the clean verified commit and follow the [2.4.2-only tag procedure](#242-only-tag-procedure-r-03-excluded-owner-decision-2026-12-23).

```powershell
$versionName = '2.4.2'
$versionCode = 38
$certificate = '57924ea72ad0e2a935d0d7928acc9275f1c3e767f8c0600db5e0418ff1cb7d9d'
python tools/release_build_record.py build --output dist/2.4.2-build.json `
  --version $versionName --version-code $versionCode --certificate $certificate
$buildOutputs = 'dist/2.4.2-build-outputs/app/outputs'
```
- Application and baseline-profile dependencies are locked in `app/gradle.lockfile` and `baselineprofile/gradle.lockfile`. `settings-gradle.lockfile` is only a generated empty settings lockfile (`empty=incomingCatalogForLibs0`); it does not lock buildscript/plugin dependencies, which are covered by `gradle/verification-metadata.xml` checksums and verification instead. When dependencies change, update the files in the same commit:
  `.\gradlew.bat :app:dependencies --write-locks`,
  `.\gradlew.bat :baselineprofile:dependencies --write-locks`,
  `.\gradlew.bat --write-locks help` (rewrites the empty settings lockfile), and
  `.\gradlew.bat --write-verification-metadata sha256 help`.
  `verify-metadata=true`, `verify-signatures=false`; dependency signatures are a separate task.

## 1. Checks before tagging

**Hosted CI (future releases; recommended post-release for 2.4.2):** for future releases, the PR to `master` must pass build, instrumentation, `dependency-review`, and CodeQL. Record the PR SHA and result links, and separately retain successful `build`, `instrumentation (31)`, `instrumentation (36)`, and CodeQL results for the final `master` merge commit that the tag will reference. For 2.4.2, under the owner decision of 2026-12-23 removing R-03 and lifting HOLD, hosted build, instrumentation, Dependency Review and CodeQL Kotlin analysis on the final `master` SHA are recommended post-release checks and not release blockers; record any available results but do not hold the 2.4.2 tag for them. Kotlin is pinned to 2.4.21 to stay within the pinned extractor's supported `<2.4.30` range; for future releases the final hosted analysis must still confirm Kotlin extraction on that SHA.

```powershell
.\gradlew.bat :app:createDebugUnitTestCoverageReport
python tools/check_coverage.py app/build/reports/coverage/test/debug/report.xml --by-package --minimum-line-coverage 80 --minimum-branch-coverage 80 --minimum-instruction-coverage 80 --minimum-method-coverage 80 --minimum-class-coverage 80 --minimum-complexity-coverage 80
python tools/check_locales.py
python -m unittest discover -s tools
.\gradlew.bat :app:lintDebug
.\gradlew.bat :app:ktlintCheck
.\gradlew.bat :app:detekt
.\gradlew.bat :app:assembleDebug
.\gradlew.bat :app:assembleRelease
.\gradlew.bat :app:bundleRelease
```

Coverage must meet the same six 80% JaCoCo counter thresholds enforced by [CI](.github/workflows/ci.yml). If the local XML is not fresh, use the result artifact from CI for the exact commit being reviewed.

Check the following:

- JVM and Python tests finish with zero failures and errors. Record the counts and compare them with the latest plan results;
- lint: 0 errors; no new ktlint/detekt findings;
- locale parity and no hard-coded Russian UI strings (`check_locales.py`);
- instrumentation on API 31 and API 36, process-death smoke, release smoke, and upgrade over the previous release — in CI and/or locally on AVDs. **Device-evidence caveat (2026-12-24):** the latest device probes for the current 2.4.2 candidate were collected on earlier commits, not on the final integrated HEAD; the local READY confirmation relies on JVM, Python and static checks. Repeat the device checks on the final tag commit before claiming device evidence for that SHA; they remain required for the 2.4.2 release decision unless the owner records an explicit limitation;
- the debug storage/migration instrumentation (`LargeHistoryMeasurementTest`) reports both status payloads (`trainchat_l01_history` and `trainchat_l01_migration`) for each API and passes `tools/acceptance_policy.json`; `check_l01_instrumentation.py --api` accepts only `31` or `36`, and `--verify` rechecks the written provenance JSON (`source_commit`, `log_sha256`, `log_bytes`) against the raw log;
- record the build record file from the clean checkout (future releases only; not required for 2.4.2); release artifacts and debug fixtures must come from that identical source commit. For future releases, the pre-tag manifest command recomputes the acceptance verdict and rejects mismatched source, version, certificate, APK/AAB/mapping bytes or debug artifact identities;
- verify the APK with the script (v3, `CN=TrainChat` and certificate SHA-256, `versionCode`/`versionName`, `minSdk=31`, not debuggable, not profileable, `allowBackup=false`, targetSdk 36, 14 Android permissions for the BLE candidate including `ACCESS_NETWORK_STATE` and Media3 `WAKE_LOCK` and one app signature permission, SHA-256 and size):

```powershell
& "$env:ProgramFiles\Git\bin\bash.exe" .github/scripts/verify-release-apk.sh $buildOutputs/apk/release/app-release.apk `
  --version-code 38 --version-name 2.4.2 `
  --cert-sha256 57924ea72ad0e2a935d0d7928acc9275f1c3e767f8c0600db5e0418ff1cb7d9d
```

- The AAB is for `dev.trainchat` and the verified version, signed with the same production certificate, passes `jarsigner -verify` and `bundletool validate`. Record its SHA-256 and size in the report. Also retain `$buildOutputs/mapping/release/mapping.txt`.
- Update the Data Safety draft from the actual dependency graph and network flows. It is preparation material, not a Play Console submission.

## 2. Publication

**2.4.2 exception (R-03 excluded by owner decision 2026-12-23):** the signed acceptance matrix, build record and manifest below are not part of 2.4.2 release scope. The upgrade/matrix/soak commands in this section remain the acceptance path for future releases and are optional local verification for 2.4.2. For the 2.4.2 tag, build the release APK/AAB on the clean verified commit and use the [2.4.2-only tag procedure](#242-only-tag-procedure-r-03-excluded-owner-decision-2026-12-23).

- Before tagging, prepare `docs/releases/<version>.md`, a `CHANGELOG.md` entry, and the status in `PLAN.md`/`README.md`. Repeat checks on the final commit.
- Prepare an English-language API 31/36 AVD pair (shared emulated Wi-Fi only for older Wi-Fi baselines) and set `$hostSerial` and `$guestSerial` from `adb devices -l`. Start each upgrade order, the legacy migration and the signed matrix from fresh AVD state. Use [the setup instructions](SETUP.md#release-acceptance-environment) for test fixtures and emulator preparation.
- Resolve `$adb` to the Platform Tools executable from the SDK in `local.properties`. Keep the resolved path and emulator revisions in the run record.
- Place the published APKs in `dist` as `TrainChat-2.4.1-release.apk` and `TrainChat-2.3.3-release.apk`. Use the same signed candidate for all upgrade and matrix runs. Set `$photo` to the synthetic image path and `$video` and `$differentVideo` to the two video fixture paths.

```powershell
python tools/release_acceptance.py --adb $adb --host $hostSerial --guest $guestSerial `
  --baseline dist/TrainChat-2.4.1-release.apk `
  --candidate $buildOutputs/apk/release/app-release.apk `
  --candidate-code 38 --first guest --photo $photo `
  --output dist/2.4.2-upgrade-guest.json
```

- Repeat on a clean pair with `--first host` and save `dist/2.4.2-upgrade-host.json`. For the separate 2.3.3 migration, select the 2.3.3 baseline APK, replace `--first guest` with `--legacy --baseline-code 35` and write `dist/2.4.2-upgrade-233.json`. Keep `--photo $photo` in all three runs. Verify the SHA-256 of each baseline against the corresponding published APK. U-01 requires evidence for texts, photos, reactions, settings and recent rooms on both devices after both have been upgraded.
- Use the debug APK and test APK from the isolated build. Run the matrix on a fresh API 31/36 pair. The JSON records the artifact SHA, roles, expected behavior and observed checks per row. It requires both compatible upgrade orders and the legacy migration against the supplied candidate SHA.

```powershell
$sourceCommit = (git rev-parse HEAD).Trim()
python tools/release_matrix.py --adb $adb --host $hostSerial --guest $guestSerial `
  --candidate $buildOutputs/apk/release/app-release.apk --candidate-code 38 `
  --source-commit $sourceCommit `
  --photo $photo --video $video --different-video $differentVideo `
  --history-app $buildOutputs/apk/debug/app-debug.apk `
  --history-tests $buildOutputs/apk/androidTest/debug/app-debug-androidTest.apk `
  --upgrade-evidence dist/2.4.2-upgrade-host.json dist/2.4.2-upgrade-guest.json `
    dist/2.4.2-upgrade-233.json --output dist/2.4.2-matrix.json
```

- `tools/acceptance_policy.json` (or `--policy`) is the single threshold source for both direct and combined reports: 25/25/40 s write and read limits for 1,000/2,500/5,000 messages, 5 s open, 128 MiB sampled PSS delta, 64 MiB encrypted file size, 60 s / 160 MiB legacy-migration limits for both 5,000-message formats, 600 s ADB watchdog and a soak of at least 1,800 s with four exchanges. The validator checks the actual measurements, verification flags and source/removal evidence instead of trusting a report's `within_storage_budget` flag.
- Existing partial reports can be combined for the same candidate, version and source commit with `python tools/release_matrix.py --candidate <apk> --candidate-code 38 --source-commit $sourceCommit --output <combined.json> --combine <report>... --upgrade-evidence <upgrade>...`. Each input report is fully validated, a later clean rerun supersedes an earlier failure while retaining the failure in `superseded_*_failures`, and L-01 soak and storage components must independently pass the same policy. A missing/failed row or component keeps the combined result incomplete or failed and exits nonzero.
- L-01 requires a signed session of at least 30 minutes with bidirectional text, sampled PSS, crash and ANR checks, and photo recovery after both processes restart. The debug workload also writes and reopens 1,000, 2,500 and 5,000 messages with one photo per ten messages on each API, and separately migrates 5,000-message 2.3.3 single-file and 2.4.1 per-room legacy snapshots. Record the measured values, migration verification and R8-10 read-error/recovery tests. `--history-storage-budget-mib` is diagnostic only and must match the policy.
- Store the matrix at `dist/2.4.2-matrix.json` and keep its input reports, instrumentation results, build record and CI links with the release archive. Inspect `rows.L-01.checks.large_history` (both APIs, workloads, migration), `rows.C-01.checks.qr_fixture`, `rows.N-01.checks.stale_action_fixture`, `rows.N-01.checks.keyguard_privacy_evidence` with `keyguard_settings_restored`, `rows.M-01.checks.delivery_read`, and the paused P-01/N-01 seek observations, and U-01 per-device preserved data. For the 2.4.2 candidate the owner removed R-03 and the signed-matrix/build-record gates on 2026-12-23 and lifted HOLD; these matrix/build-record steps are not required for 2.4.2 and remain documented for future releases. [Known acceptance gaps](docs/reviews/2026-12-20-release-readiness.md#current-review-of-242)

### Tag the accepted build

For 2.4.2, use the [2.4.2-only exception](#242-only-tag-procedure-r-03-excluded-owner-decision-2026-12-23). The manifest/build-record/acceptance procedure described under [future releases](#future-releases-manifestbuild-recordmatrix-gate) remains the gate after 2.4.2.

#### 2.4.2-only tag procedure (R-03 excluded, owner decision 2026-12-23)

The owner removed R-03 (signed production artifact, build record and signed acceptance matrix) from the 2.4.2 release scope and lifted HOLD. For the 2.4.2 tag, skip `release_build_record.py`, the signed matrix and `release_manifest.py create`; tag the verified clean release commit with an annotated tag whose plain-text message records the source commit, version, certificate and APK/AAB/mapping hashes:

```powershell
$versionName = '2.4.2'
$versionCode = 38
$certificate = '57924ea72ad0e2a935d0d7928acc9275f1c3e767f8c0600db5e0418ff1cb7d9d'
if (git status --porcelain) { throw 'Commit or clean the working tree before tagging' }
.\gradlew.bat :app:assembleRelease :app:bundleRelease
if ($LASTEXITCODE -ne 0) { throw 'Release build failed' }
$apk = 'app\build\outputs\apk\release\app-release.apk'
$aab = 'app\build\outputs\bundle\release\app-release.aab'
$mapping = 'app\build\outputs\mapping\release\mapping.txt'
& "$env:ProgramFiles\Git\bin\bash.exe" .github/scripts/verify-release-apk.sh $apk `
  --version-code $versionCode --version-name $versionName `
  --cert-sha256 $certificate
if ($LASTEXITCODE -ne 0) { throw 'Release APK verification failed' }
$commit = (git rev-parse HEAD).Trim()
$apkSha = (Get-FileHash -LiteralPath $apk -Algorithm SHA256).Hash.ToLowerInvariant()
$aabSha = (Get-FileHash -LiteralPath $aab -Algorithm SHA256).Hash.ToLowerInvariant()
$mappingSha = (Get-FileHash -LiteralPath $mapping -Algorithm SHA256).Hash.ToLowerInvariant()
$annotation = @(
  "$versionName ($versionCode) from $commit"
  "Certificate SHA-256: $certificate"
  "APK SHA-256: $apkSha bytes: $((Get-Item -LiteralPath $apk).Length)"
  "AAB SHA-256: $aabSha bytes: $((Get-Item -LiteralPath $aab).Length)"
  "Mapping SHA-256: $mappingSha bytes: $((Get-Item -LiteralPath $mapping).Length)"
  'R-03 excluded by owner decision 2026-12-23: no signed acceptance matrix, build record or release manifest is in this annotation.'
) -join "`n"
git tag -a "v$versionName" -m $annotation
if ($LASTEXITCODE -ne 0) { throw 'Failed to create tag' }
```

- `release_manifest.py verify-tag` accepts the plain-text annotation for 2.4.2. It verifies the source commit, version, version code, certificate and APK hash and size. It checks the format of the AAB and mapping entries. Compare their hashes and sizes against the archived files locally. Future releases require the JSON manifest and an isolated build record from `release_build_record.py build`.
- Verify the AAB with `jarsigner -verify` and `bundletool validate`, confirm the signer matches the APK, and keep the APK/AAB/mapping hashes in the local release archive. The `verify-tag.yml` `verify-release` job still builds the tag with a temporary key and checks version/certificate fields. The `verify-published-apk` job runs `release_manifest.py verify-tag` and then `verify-release-apk.sh` with the production certificate SHA-256, so it validates the 2.4.2 plain annotation as well as the published APK. Verify the downloaded public APK locally with `verify-release-apk.sh <apk> --version-code 38 --version-name 2.4.2 --cert-sha256 $certificate --apk-sha256 $apkSha`; `--cert-sha256` is mandatory for production `CN=TrainChat` verification and is waived only for temporary-key CI smoke builds.

#### Future releases (manifest/build-record/matrix gate)

Proceed after all release criteria in the plan pass. Run from the clean verified checkout of the release commit. `release_manifest.py create` requires `--aab`, `--mapping`, `--build-record` and `--acceptance`; it validates the build record types/timestamps/artifact hashes, verifies the AAB-embedded R8 mapping, invokes the shared report validator with complete-pass and source-commit requirements, compares debug artifact identities and resolves `--policy` (default `tools/acceptance_policy.json`). Missing, failed or mismatched evidence causes validation to exit nonzero before writing the manifest. Archive the one-line manifest used in the annotated tag.

```powershell
$versionName = '2.4.2'
$versionCode = 38
$certificate = '57924ea72ad0e2a935d0d7928acc9275f1c3e767f8c0600db5e0418ff1cb7d9d'
$apk = Join-Path $buildOutputs 'apk/release/app-release.apk'
$apkSha = (Get-FileHash -LiteralPath $apk -Algorithm SHA256).Hash
$manifest = python tools/release_manifest.py create --apk $apk `
  --aab $buildOutputs/bundle/release/app-release.aab `
  --mapping $buildOutputs/mapping/release/mapping.txt `
  --build-record dist/2.4.2-build.json `
  --acceptance dist/2.4.2-matrix.json `
  --version $versionName --version-code $versionCode --certificate $certificate
if ($LASTEXITCODE -ne 0) { throw 'Failed to validate build record/acceptance and create manifest' }
if (($manifest | ConvertFrom-Json).artifacts.apk.sha256 -ne $apkSha) {
    throw 'Manifest APK SHA-256 differs from the accepted APK'
}
Set-Content -LiteralPath dist/accepted-release.json -Value $manifest -Encoding Ascii
git tag -a "v$versionName" -F dist/accepted-release.json
if ($LASTEXITCODE -ne 0) { throw 'Failed to create tag' }
python tools/release_manifest.py verify-tag --apk $apk `
  --version $versionName --version-code $versionCode --certificate $certificate
if ($LASTEXITCODE -ne 0) { throw 'Tag and APK verification failed' }
```

- Build the signed artifacts and matching debug artifacts from the same clean commit, then finish `2.4.2-build.json` before running acceptance. The final matrix must name the same APK SHA-256 and `source_commit`, and the annotated tag must point to that same commit. These steps apply to future releases; 2.4.2 uses the exception above.

- Push the tag and attach the accepted APK as `TrainChat-<version>-release.apk`. Use `docs/releases/<version>.md` for the GitHub Release description. On `release: published`, workflow `verify-tag.yml` downloads the published APK, compares its size and SHA-256 with the annotated tag manifest (or the plain 2.4.2 annotation under the exception), and checks the production certificate, version, package, SDK, and approved permission list. For 2.4.2, `verify-published-apk` validates the plain annotation record and the downloaded APK; verify the downloaded public APK locally with the same recorded SHA-256 as described in the 2.4.2 exception.
- Local archive: signed APK/AAB, R8 mapping, audit/evidence, Data Safety draft, and the previous release APK for upgrade checks. Do not include keys, `keystore.properties`, or passwords.
- Do not submit to Google Play without a separate decision.
- Record publication in the plan after checking the APK downloaded from GitHub Release (SHA-256, installation over the previous version, launch, and smoke check).

## 3. Rollback

- Before tagging: `git revert` the problematic commit, rebuild, and rerun checks.
- After tagging: issue a new patch release with a new `versionCode`; do not move the tag or rewrite history.
