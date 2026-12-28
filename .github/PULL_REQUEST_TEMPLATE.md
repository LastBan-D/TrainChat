## What changed
<!-- Briefly describe the bugs fixed / features added. Link to the task or plan. -->

## How it was verified
<!-- List checks run and their results. -->
- [ ] `:app:testDebugUnitTest` — passed
- [ ] `check_coverage.py` — all six JaCoCo counters at 80%
- [ ] `:app:lintDebug` — 0 errors
- [ ] `:app:ktlintCheck` — passed
- [ ] `:app:detekt` — passed
- [ ] `:app:assembleDebug` — passed

## Checklist
- [ ] Commit subjects use a required prefix (`fix:`/`docs:`/`test:`/`ci:`); see [CONTRIBUTING.md](https://github.com/LastBan-D/TrainChat/blob/master/CONTRIBUTING.md)
- [ ] Dependencies did not change, **or** `*.lockfile` and `gradle/verification-metadata.xml` were updated
- [ ] `keystore.properties`, `*.jks`, or other secrets are not included in the diff
- [ ] Documentation (README/CHANGELOG/release notes) was updated if behavior changed
