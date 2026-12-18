# Android startup, build variants, and toolchain

18.12.2026 · `rust-rewrite` · automated AVD run.

## Findings and changes

- The first launch on API 31 failed while loading `libtrainchat_app.so`:
  Skia `0.157.0` imports `std::__ndk1::__hash_memory`, which the project's
  pinned NDK 28.2 libc++ did not export. The NDK 30.0.16248370 libc++ exports
  this symbol. Updated Gradle, the build script, both workflows, and active
  setup/release documentation to NDK 30.0.16248370.
- Native Rust threads could not resolve app classes through `FindClass`.
  `NativeBridge.init` now passes global references for NativeBridge,
  PlayerBridge, WifiBridge, and MediaStoreBridge to Rust. All Rust static
  bridge calls resolve those references. This fixes cold startup on API 31
  and API 36; worker callbacks for each bridge and repeated Activity creation
  still need B09 tests.
- `scripts/build-android.sh` now rejects unsupported modes before creating
  files, pins Rust 1.96 by default, uses `--locked` and links the shared C++
  runtime. Each run builds to a fresh variant-specific directory, replaces
  `jniLibs` from that directory, then runs Gradle. Debug/release/debug produced
  only the four expected ABI/runtime libraries in each variant.

## Verification

Toolchain: Rust 1.96.1, cargo-ndk 4.1.2, JDK 21.0.13.1, Android platform 36,
build-tools 37.0.0, NDK 30.0.16248370. AVDs used Google APIs x86_64 images for
API 31 and API 36; both completed boot and Package Manager checks.

- Debug launch: API 31 and API 36. API 36 release launch also passed; after
  release, debug was reinstalled and launched again on API 36. No app crash,
  unresolved native symbol, or initialization error appeared in the captured
  logcat windows. The 16-KB API 36 AVD reported `PAGE_SIZE=16384`; debug also
  launched there. Its first boot showed a System UI ANR once; selecting Wait
  recovered the system UI, after which TrainChat was foregrounded and no app
  exception was recorded.
- `scripts/build-android.sh debug`, `release`, then `debug` all succeeded.
  The release APK passed `.github/scripts/verify-release-apk-rust.sh`: package
  `dev.trainchat.app`, versionCode 1, versionName 3.0.0, minSdk 31, v3
  signature. The deliberately missing-key release check failed closed as
  intended.
- The new `scripts/check-android-toolchain.sh` ran locally and reported the
  pinned Rust 1.96.1, cargo-ndk 4.1.2, Java 21.0.13.1, platform 36,
  build-tools 37.0.0, and NDK 30.0.16248370. Its first local attempt exposed
  that the machine's default Rust is 1.99; the checker now explicitly invokes
  the same `RUST_TOOLCHAIN` (default 1.96) as the build script.
- `scripts/tests/test-build-android.sh` passed with mocked Cargo and Gradle. It
  verifies invalid/extra arguments make no changes, no-argument debug mode,
  `--locked` propagation, ABI output replacement after success, correct debug
  Gradle task, and preservation of existing JNI inputs when native compilation
  fails after creating the first ABI output. The harness is now part of the CI
  Android job.
- `scripts/verify-android-apk-libs.sh` passed on both existing variants. Each
  APK contains `libtrainchat_app.so` and `libc++_shared.so` for arm64-v8a and
  x86_64; it is now run in CI after the debug and test-key release builds.
- Android lint and JVM tests reran from the nested `android/` project: 19 unit
  tests passed; lint produced 0 errors and 9 warnings. Android Rust Clippy
  passed with `--locked -D warnings` for both ABIs after setting
  `ANDROID_PLATFORM=android-36` and the matching `ANDROID_JAR`. CI now runs
  these checks, uploads lint XML, analyzes the nested module in CodeQL, and
  updates both Gradle roots through Dependabot. CodeQL's actual source list
  still awaits the first remote workflow run.
- A03.2 cold-cache attempt: `cargo +1.96 fetch --locked` populated a new,
  previously empty Cargo home. The new target directory then failed while
  downloading Slint's Skia 0.157 prebuilt from GitHub (`curl` Schannel error
  35); its fallback source download from codeload.github.com failed the same
  way. The first offline attempt also exposed one crate not included by
  target-filtered fetch. A full `cargo fetch --locked` was started, but the
  online build still could not obtain the non-Cargo Skia prebuilt. This attempt
  does not count as a successful cold build. `build-android.sh` now exports
  `ANDROID_NDK` as well as `ANDROID_NDK_ROOT`/`ANDROID_NDK_HOME`, so Skia's
  source fallback receives the selected NDK if that path is used later.
- `:app:testDebugUnitTest`: 19 tests passed (15 HotspotState, 4
  InterceptingPlayer). `:app:lintDebug`: 0 errors, 9 warnings; warning details
  remain in `android/app/build/reports/lint-results-debug.xml`.
- Updated Android instrumentation suite: 4 tests per AVD passed on API 31,
  API 36 and API 36/16 KB. It now re-creates/closes `TrainChatActivity` three
  times in a row, exercising class re-registration and foreground lifecycle JNI
  callbacks. The JUnit checker reported 12 tests, 0 failures/errors.
- `cargo +1.96 fmt --all -- --check`, `cargo +1.96 test --locked --workspace`
  (77 app + 24 integration + 112 core),
  `cargo +1.96 clippy --locked --workspace --all-targets -- -D warnings`, and
  `python -m unittest discover -s tools` (62 tests) passed.
- Invalid build mode returned exit 2 without changing either JNI input file.
- `zipalign -c -P 16 -v 4` passed on the debug APK. `llvm-readelf -l` showed
  0x4000 alignment for every LOAD segment in each bundled TrainChat and
  libc++ library for both ABIs.
- A fresh `CARGO_TARGET_DIR=C:\Temp\TrainChatToolchain\target-fresh` Android
  debug build succeeded with `CARGO_NET_OFFLINE=true`; the crate source/archive
  cache was already populated by the earlier builds.
- Debug APK SHA-256:
  `117247f40b2c6ddab4582259cfec77a54e5e5bc54b34a93ccfc708d0df6fcb41`.
  Temporary-key release APK SHA-256:
  `59b027dbf509257948dc15f90ee23a6e54ac2bf57d315292cfc3457c28904b58`.

Screens and accessibility-tree captures:

- API 31 home: `artifacts-rust-api31.png`, `artifacts-rust-api31.xml`.
- API 36 home: `artifacts-rust-api36.png`, `artifacts-rust-api36.xml`.
- API 36 diagnostics settings/view:
  `artifacts-rust-api36-diagnostics.png`,
  `artifacts-rust-api36-diagnostics-view.png`,
  `artifacts-rust-api36-diagnostics-view.xml`.
- API 36 16-KB page-size home:
  `artifacts-rust-api36-16k-final.png`.

## Still open

- A03 cold/offline Android build still needs a successful Skia prebuilt fetch
  in an empty Cargo home, then the offline rebuild and both ABI artifacts.
  GitHub/codeload download attempts from this Windows environment fail in
  Schannel before the native build can start.
- AVD instrumentation, UI journeys, 16-KB image, permission-boundary matrix,
  and two-device/network scenarios.
- R12 runtime logcat comparison and a test receiver through the actual chooser;
  sanitized event formatting and `ACTION_SEND` payload construction now have
  unit/instrumentation coverage documented in
  `docs/reviews/2026-12-18-rust-r12-progress.md`.
- R13 worker-thread calls for every bridge and recovery after a JNI error.
  Repeated Activity creation/close lifecycle has now passed the instrumentation
  suite described above. A Java exception marker was also verified absent from
  both the stored key-error summary and filtered `TrainChatKeystore` logcat.
