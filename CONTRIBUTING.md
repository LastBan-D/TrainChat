# Contributing to TrainChat

Development on `feature/ble-only` continues in [draft PR #24](https://github.com/LastBan-D/TrainChat/pull/24). Read the [BLE transport guide](docs/ble-architecture.md) before changing discovery, reconnects or playback timing.

## Environment

- **JDK 21+** (locally checked with JBR 25; CI uses Temurin 21).
- Android SDK 37.1 (`compileSdk 37`, minor 1), `targetSdk 36`, `minSdk 31`.
- Installation details are in [SETUP.md](SETUP.md).

## Build, tests, and lint

Before each commit, run from the repository root:

```powershell
.\gradlew.bat :app:testDebugUnitTest
.\gradlew.bat :app:createDebugUnitTestCoverageReport
python tools/check_coverage.py app/build/reports/coverage/test/debug/report.xml --by-package --minimum-line-coverage 80 --minimum-branch-coverage 80 --minimum-instruction-coverage 80 --minimum-method-coverage 80 --minimum-class-coverage 80 --minimum-complexity-coverage 80
.\gradlew.bat :app:lintDebug
.\gradlew.bat :app:ktlintCheck
.\gradlew.bat :app:detekt
.\gradlew.bat :app:assembleDebug
.\gradlew.bat :app:assembleRelease
```

- Tests must pass: 0 failures, 0 errors.
- Coverage must pass all six JaCoCo counters at 80% (`--by-package`); use a fresh report or CI results for the reviewed commit.
- Lint must report 0 errors; do not add new warnings.
- ktlint and detekt must have no new findings.
- In CI, `assembleRelease` checks R8 and signs with a temporary key. Locally it requires `keystore.properties` (see `RELEASE.md`).

## Bluetooth changes

Run the relevant JVM connection, transport and sync tests first. Cover cancellation, timeout, permission denial and stale attempts. Keep the original encrypted history fixtures and the pre-upgrade path for older transports. Document manual retry separately from automatic recovery.

For paired testing, follow the [two-AVD plan](docs/ble-emulators.md). Record the APK digest and versions of both images and Emulator. Distinguish an unavailable environment from a failed assertion. Use synthetic media and remove sensitive values from uploaded diagnostics.

## CI checks

The four workflows run under different conditions. Check the YAML files rather than relying on descriptions in older notes.

| Workflow | File | Triggers |
|---|---|---|
| CI | `.github/workflows/ci.yml` | push to `master` and `feature/**`; any pull request |
| Dependency Review | `.github/workflows/dependency-review.yml` | any pull request |
| CodeQL | `.github/workflows/codeql.yml` | push and pull request to `master`; Mondays at 05:27 UTC |
| Verify release tag | `.github/workflows/verify-tag.yml` | push of `v*` tag; `release: published` event (checks the production signature of the published APK and verifies the tag manifest or the plain 2.4.2 annotation) |

Branches `plan/**` have no push triggers; they are checked only by pull requests. Changes to triggers or branch patterns must be agreed with the owner and recorded in `PLAN.md`. Kotlin Gradle plugin/compiler is pinned to 2.4.21, within the pinned CodeQL extractor's supported Kotlin `<2.4.30` range. The workflow uses manual `:app:assembleDebug --no-build-cache` so Kotlin compilation is traced. For 2.4.2, under the owner decision of 2026-12-23 removing R-03 and lifting HOLD, hosted CI and CodeQL Kotlin analysis are recommended post-release checks, not release blockers; a successful hosted Kotlin analysis on the final candidate SHA remains a gate for future releases (R8-05). `release_manifest.py verify-tag` accepts the plain-text 2.4.2 tag annotation (source commit, version, certificate, APK SHA-256/bytes and AAB/mapping record) only for 2.4.2; future releases require the JSON manifest. See [PLAN.md](PLAN.md#owner-decision-2026-12-23-r-03-removed-hold-lifted).

## Commit rules

A subject prefix is required:

- `fix:` — bug fix;
- `docs:` — documentation only (README, PLAN, CHANGELOG, release notes);
- `test:` — tests only;
- `ci:` — CI/workflows/build metadata only.

Examples: `fix: prevent history quarantine from restoring a cleared file`, `docs: add dates to the 2.3.2/2.3.3 CHANGELOG entries`.

Write the descriptive part in English, on one line, and do not use “WIP” in master.

## Pull requests

Include in the PR description:

- what changed and why (link to a task/review in `PLAN.md` or a review report);
- which checks were run (tests, JaCoCo coverage with all six counters at 80%, `ktlintCheck`, `detekt`, `lintDebug`, `assembleDebug`, and instrumentation where applicable, with results);
- if the protocol or history format changes, how compatibility with older versions is handled;
- if dependencies changed, whether `*.lockfile` and `gradle/verification-metadata.xml` were updated (otherwise a clean build fails; see `RELEASE.md`).

## Do not commit

- `keystore.properties` and `*.jks` — release signing keys; only `keystore.properties.example` with placeholders belongs in git;
- `local.properties`, `.env*`, keys (`*.p12`, `*.pem`, `*.key`), or `*.hprof` — all are already in `.gitignore`;
- APK/AAB files or `build/` and `dist/` directories.

## License

Contributions are accepted under the [MIT](LICENSE) license.
