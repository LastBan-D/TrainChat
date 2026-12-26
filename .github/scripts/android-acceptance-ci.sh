#!/usr/bin/env bash
set -euo pipefail

# AGP 9.5.3 не может сериализовать navigationJsons в конфигурационный
# кэш для androidTest — без флага задача падает до запуска тестов.
bash ./gradlew :app:createDebugAndroidTestCoverageReport --no-daemon --no-configuration-cache
test -f app/build/outputs/androidTest-results/connected/debug/test-result-exit-code.txt
test "$(cat app/build/outputs/androidTest-results/connected/debug/test-result-exit-code.txt)" = "0"
# Separate instrumentation processes exercise actual SharedPreferences persistence.
for phase in save verify; do
  adb shell am force-stop dev.trainchat.debug
  result=$(adb shell am instrument -w -e resumePhase "$phase" \
    -e class dev.trainchat.data.ResumeAfterRestartTest \
    dev.trainchat.debug.test/androidx.test.runner.AndroidJUnitRunner)
  printf '%s\n' "$result"
  grep -Eq '^OK \(1 test\)[[:space:]]*$' <<< "$result"
done

# Android instrumentation reports measurements in status bundles, but the
# Gradle task's exit code alone does not enforce storage/time/migration limits.
l01_dir="app/build/outputs/acceptance"
mkdir -p "$l01_dir"
l01_log="$l01_dir/l01-api-$1-instrumentation.txt"
# The connected Gradle task uninstalls its APKs before returning.
adb install -r app/build/outputs/apk/debug/app-debug.apk
adb install -r app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk
adb shell am instrument -w -r -e class dev.trainchat.data.LargeHistoryMeasurementTest \
  dev.trainchat.debug.test/androidx.test.runner.AndroidJUnitRunner > "$l01_log" 2>&1
python3 tools/check_l01_instrumentation.py --log "$l01_log" --api "$1" \
  --output "$l01_dir/l01-api-$1.json"
python3 tools/check_l01_instrumentation.py --verify --log "$l01_log" --api "$1" \
  --output "$l01_dir/l01-api-$1.json"
python3 tools/check_notification_instrumentation.py --serial "$ANDROID_SERIAL" --api "$1" \
  --output "$l01_dir/n01-api-$1.json"
python3 tools/process_death_smoke.py --serial "$ANDROID_SERIAL"
if [ "$1" = "36" ]; then
  bash ./gradlew :app:generateBaselineProfile --no-daemon --no-configuration-cache
  test -s app/src/release/generated/baselineProfiles/baseline-prof.txt
  # Drift-check: профиль зависит от среды эмулятора, поэтому расхождение
  # с committed-файлом сначала показываем предупреждением (не валим job),
  # а разработчик перегенерирует и коммитит актуальный baseline-prof.txt.
  if ! git diff --quiet -- app/src/release/generated/baselineProfiles/baseline-prof.txt; then
    echo "::warning::baseline-prof.txt differs from committed file; regenerate and commit it"
    git diff --stat -- app/src/release/generated/baselineProfiles/baseline-prof.txt || true
  fi
  # Эмулятор отмечается benchmark-библиотекой как нереалистичное
  # устройство; CI сохраняет startup/frame-метрики для регрессий,
  # но их нельзя трактовать как аппаратную производительность.
  bash ./gradlew :baselineprofile:connectedBenchmarkReleaseAndroidTest --no-daemon --no-configuration-cache \
    --project-prop=android.testInstrumentationRunnerArguments.androidx.benchmark.suppressErrors=EMULATOR
  test -f baselineprofile/build/outputs/androidTest-results/connected/benchmarkRelease/test-result-exit-code.txt
  test "$(cat baselineprofile/build/outputs/androidTest-results/connected/benchmarkRelease/test-result-exit-code.txt)" = "0"
fi

# Keep the CI-signed minified APK smoke distinct from production upgrade acceptance.
ci_key_password="$(openssl rand -hex 32)"
keytool -genkeypair -keystore "$RUNNER_TEMP/ci-smoke-release.jks" -alias ci \
  -keyalg RSA -keysize 2048 -validity 1 \
  -storepass "$ci_key_password" -keypass "$ci_key_password" \
  -dname "CN=TrainChat CI" -noprompt
printf 'storeFile=%s/ci-smoke-release.jks\nstorePassword=%s\nkeyAlias=ci\nkeyPassword=%s\n' \
  "$RUNNER_TEMP" "$ci_key_password" "$ci_key_password" > "$RUNNER_TEMP/ci-smoke-keystore.properties"
unset ci_key_password
TRAINCHAT_KEYSTORE_PROPERTIES="$RUNNER_TEMP/ci-smoke-keystore.properties" \
  bash ./gradlew :app:assembleRelease --no-daemon
version_code=$(sed -n 's/^[[:space:]]*versionCode = \([0-9][0-9]*\).*/\1/p' app/build.gradle.kts | head -1)
version_name=$(sed -n 's/^[[:space:]]*versionName = "\([^"]*\)".*/\1/p' app/build.gradle.kts | head -1)
bash .github/scripts/verify-release-apk.sh app/build/outputs/apk/release/app-release.apk \
  --version-code "$version_code" --version-name "$version_name" --cn "TrainChat CI"
adb install -r app/build/outputs/apk/release/app-release.apk
python3 tools/process_death_smoke.py --serial "$ANDROID_SERIAL" --package dev.trainchat
