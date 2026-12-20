# TrainChat release procedure

Release conditions are described in [PLAN.md](PLAN.md); the current status is at the beginning of the plan. This file is the working checklist. Commands use PowerShell from the repository root; `&&` does not work in PowerShell 5.1, so run Gradle tasks one at a time.

Release from a verified `master` commit after the PR is accepted. Put the tag on that commit; do not create a separate release branch.

## Release status

- **Latest published release: 2.4.1 (`versionCode 37`).** Tag `v2.4.1` points to `6aa610a4059c8bb5866b94ab2dd2dd6e214d2953`. [GitHub Release 2.4.1](https://github.com/LastBan-D/TrainChat/releases/tag/v2.4.1)
- **2.4.0 was published:** tag `v2.4.0` at `e0f7b676372311be53feb57d53056a632c7b01e5`, [GitHub Release](https://github.com/LastBan-D/TrainChat/releases/tag/v2.4.0). Tags and Releases are immutable; fixes ship as a new patch.
- **Next local candidate: 2.4.2 (`versionCode 38`).** Acceptance conditions and open scenarios are in [PLAN.md](PLAN.md).
- By the owner's decision on 2026-12-16, the manual U/C/P/M/N/L matrix was removed from the release gate. Acceptance uses autonomous automated tests, instrumentation on API 31/36 AVDs, process-death/release smoke, hosted CI, and verification of the published APK. Automation limits (physical devices/OEMs, real Wi-Fi/hotspot, QR camera, TalkBack, CodeQL) are recorded in the report and are not represented as manual checks.
- Submitting an AAB to Google Play was outside the scope of release 2.4.0 and requires a separate decision; the AAB is included in the local Release archive.

## 0. Preparation

- Keep `keystore.properties` and `trainchat-release.jks` outside the project, in `%USERPROFILE%\.trainchat\secrets\` (Windows) or `~/.trainchat/secrets/`. Restrict the directory ACL to its owner. Do not enter the password in a command line, git, logs, or a report.
- Raise the version in `app/build.gradle.kts` (`versionCode`/`versionName`) in a separate commit before the build. Tag `v<version>` only on a verified `master` merge commit.
- The working tree is clean: `git status --short`.
- Dependencies are locked in `app/gradle.lockfile`, `baselineprofile/gradle.lockfile`, and `settings-gradle.lockfile`; artifact checksums are in `gradle/verification-metadata.xml`. When dependencies change, update the files in the same commit:
  `.\gradlew.bat :app:dependencies --write-locks`,
  `.\gradlew.bat :baselineprofile:dependencies --write-locks`,
  `.\gradlew.bat --write-locks help`, and
  `.\gradlew.bat --write-verification-metadata sha256 help`.
  `verify-metadata=true`, `verify-signatures=false`; dependency signatures are a separate task.

## 1. Checks before tagging

The PR to `master` must pass build, instrumentation, and `dependency-review`. Record the PR SHA and result links. Separately retain successful `build`, `instrumentation (31)`, and `instrumentation (36)` results for the final `master` merge commit that the tag will reference. Record CodeQL separately: the external Kotlin 2.5.0 blocker (github/codeql#23167) does not cancel required checks.

```powershell
.\gradlew.bat :app:createDebugUnitTestCoverageReport
python tools/check_coverage.py app/build/reports/coverage/test/debug/report.xml --minimum-line-coverage 27
python tools/check_locales.py
python -m unittest discover -s tools
.\gradlew.bat :app:lintDebug
.\gradlew.bat :app:ktlintCheck
.\gradlew.bat :app:detekt
.\gradlew.bat :app:assembleDebug
.\gradlew.bat :app:assembleRelease
.\gradlew.bat :app:bundleRelease
```

Check the following:

- tests and Python: 0 failures/errors, with counts at least as high as those recorded in the plan;
- lint: 0 errors; no new ktlint/detekt findings;
- locale parity and no hard-coded Russian UI strings (`check_locales.py`);
- instrumentation on API 31 and API 36, process-death smoke, release smoke, and upgrade over the previous release — in CI and/or locally on AVDs;
- verify the APK with the script (v3, `CN=TrainChat` and certificate SHA-256, `versionCode`/`versionName`, `minSdk=31`, not debuggable, not profileable, `allowBackup=false`, exactly 16 permissions without `WAKE_LOCK`, SHA-256 and size):

```powershell
& "$env:ProgramFiles\Git\bin\bash.exe" .github/scripts/verify-release-apk.sh app/build/outputs/apk/release/app-release.apk `
  --version-code 38 --version-name 2.4.2 `
  --cert-sha256 57924ea72ad0e2a935d0d7928acc9275f1c3e767f8c0600db5e0418ff1cb7d9d
```

- The AAB is for `dev.trainchat` and the verified version, signed with the same production certificate, passes `jarsigner -verify` and `bundletool validate`. Record its SHA-256 and size in the report. Also retain `app/build/outputs/mapping/release/mapping.txt`.
- Update the Data Safety draft from the actual dependency graph and network flows. It is preparation material, not a Play Console submission.

## 2. Publication

- Before tagging, prepare `docs/releases/<version>.md`, a `CHANGELOG.md` entry, and the status in `PLAN.md`/`README.md`. Repeat checks on the final commit.
- On two clean API 31/36 English-language AVDs, apply the production APK to data created by the previous signed APK. Repeat with the other participant updated first. The script records results and SHA-256 for both APKs. Add these to the results for the plan's other matrix rows.

```powershell
python tools/release_acceptance.py --host $hostSerial --guest $guestSerial `
  --baseline dist/TrainChat-2.4.1-release.apk `
  --candidate app/build/outputs/apk/release/app-release.apk `
  --candidate-code 38 --first guest --output dist/2.4.2-upgrade-guest.json
```

- After the gate passes, create a manifest from a clean copy of the verified `master` merge commit. Check that the APK SHA-256 matches in the acceptance JSON and manifest. Put the one-line JSON in the annotated tag message and save a copy in the archive.

```powershell
$versionName = '2.4.2'
$versionCode = 38
$certificate = '57924ea72ad0e2a935d0d7928acc9275f1c3e767f8c0600db5e0418ff1cb7d9d'
$apk = 'app/build/outputs/apk/release/app-release.apk'
$manifest = python tools/release_manifest.py create --apk $apk `
  --aab app/build/outputs/bundle/release/app-release.aab `
  --mapping app/build/outputs/mapping/release/mapping.txt `
  --version $versionName --version-code $versionCode --certificate $certificate
if ($LASTEXITCODE -ne 0) { throw 'Failed to create manifest' }
Set-Content -LiteralPath dist/accepted-release.json -Value $manifest -Encoding Ascii
git tag -a "v$versionName" -F dist/accepted-release.json
if ($LASTEXITCODE -ne 0) { throw 'Failed to create tag' }
python tools/release_manifest.py verify-tag --apk $apk `
  --version $versionName --version-code $versionCode --certificate $certificate
if ($LASTEXITCODE -ne 0) { throw 'Tag and APK verification failed' }
```

- Push the tag and attach the accepted APK as `TrainChat-<version>-release.apk`. Use `docs/releases/<version>.md` for the GitHub Release description. On `release: published`, workflow `verify-tag.yml` downloads the published APK, compares its size and SHA-256 with the annotated tag manifest, and checks the production certificate, version, package, SDK, and approved permission list.
- Local archive: signed APK/AAB, R8 mapping, audit/evidence, Data Safety draft, and the previous release APK for upgrade checks. Do not include keys, `keystore.properties`, or passwords.
- Do not submit to Google Play without a separate decision.
- Record publication in the plan after checking the APK downloaded from GitHub Release (SHA-256, installation over the previous version, launch, and smoke check).

## 3. Rollback

- Before tagging: `git revert` the problematic commit, rebuild, and rerun checks.
- After tagging: issue a new patch release with a new `versionCode`; do not move the tag or rewrite history.
