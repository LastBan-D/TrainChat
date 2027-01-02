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

For BLE changes, list the devices or AVDs, their roles, the last confirmed connection stage and any untested cases. Link only sanitized evidence. State whether tests used in-memory links, the virtual Bluetooth stack or physical devices.

## Checklist
- [ ] Commit subjects use a required prefix (`fix:`/`docs:`/`test:`/`ci:`); see [CONTRIBUTING.md](https://github.com/LastBan-D/TrainChat/blob/master/CONTRIBUTING.md)
- [ ] Dependencies did not change, **or** `*.lockfile` and `gradle/verification-metadata.xml` were updated
- [ ] `keystore.properties`, `*.jks`, or other secrets are not included in the diff
- [ ] Documentation (README/CHANGELOG/release notes) was updated if behavior changed
