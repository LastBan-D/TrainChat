# TrainChat

TrainChat is an offline Android app for synchronized playback of the same local video on two phones, with chat over Bluetooth LE. The main module is `app` (Kotlin, Compose, Media3). `baselineprofile` contains startup benchmarks. Run commands from the repository root.

## BLE branch

Use the [transport guide](docs/ble-architecture.md) and [two-AVD experiment](docs/ble-emulators.md). Preserve legacy pairing data for history import. Keep room traffic on BLE. Report isolated instrumentation, virtual Bluetooth, in-memory tests and physical runs separately. Keep room codes and addresses out of artifacts.

## Where to work

| Area | Packages under `app/src/main/java/dev/trainchat/` |
| --- | --- |
| Screens and state | `ui`, `ui/state`, `di` |
| Chat, history, and recovery | `chat`, `data` |
| Pairing and connection | `connect`, `net`, `transport`, `proto` |
| Media library and playback sync | `media`, `sync`, `ui/player` |
| Background operation and notifications | `service`, `notify`, `di` |

Tests live under `app/src/test`, `app/src/androidTest`, and `tools/test_*.py`. Keep package boundaries covered by `tools/test_architecture.py`. Check compatibility with released peers for protocol changes and released history formats for storage changes. Keep Russian fallback resources in `app/src/main/res/values` and English in `values-en`, including matching format arguments.

## Build and verification

- Use `./gradlew.bat` on Windows. See [SETUP.md](SETUP.md) for JDK and SDK versions, local configuration, and AVD setup.
- If Android CLI resolves a different SDK from Gradle, pass `android --sdk=<sdk-path>` using the SDK configured in `local.properties`.
- Use [$trainchat-verify](.agents/skills/trainchat-verify/SKILL.md) to choose tests for a change. See [CONTRIBUTING.md](CONTRIBUTING.md#build-tests-and-lint) for the full pre-commit checks and CI triggers.
- Use [$trainchat-release-acceptance](.agents/skills/trainchat-release-acceptance/SKILL.md) for signed-candidate evidence. Read [RELEASE.md](RELEASE.md) and the current gate in [PLAN.md](PLAN.md) before making a readiness claim.
- Check the version catalog, lockfiles, and `gradle/verification-metadata.xml` together when changing dependencies. See the [release procedure](RELEASE.md#0-preparation) for the update commands.
- Keep signing material out of the repository, command lines, logs, and reports. The signing configuration lives outside the checkout as described in [SETUP.md](SETUP.md#release-signing).
