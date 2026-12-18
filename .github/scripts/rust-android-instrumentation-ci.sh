#!/usr/bin/env bash
set -Eeuo pipefail

api_level="${1:?usage: rust-android-instrumentation-ci.sh API_LEVEL}"
case "$api_level" in
  31|36) ;;
  *) echo "unsupported Android API level: $api_level" >&2; exit 2 ;;
esac

results_dir=".github/artifacts/android-api${api_level}"
rm -rf "$results_dir"
mkdir -p "$results_dir"
serial="${ANDROID_SERIAL:-emulator-5554}"
export ANDROID_SERIAL="$serial"
adb_timeout="${ADB_TIMEOUT:-20}"
boot_timeout="${BOOT_TIMEOUT_SECONDS:-180}"
gradle_timeout="${GRADLE_TIMEOUT:-45m}"
package_name="dev.trainchat.app"
debug_results="android/app/build/outputs/androidTest-results/connected/debug"
marker="$results_dir/run-start.marker"
started_at="$(date -u +%Y-%m-%dT%H:%M:%SZ)"
crash_pattern='(am_crash|am_anr|am_native_crash|ANR in|Process:|Fatal signal).*dev\.trainchat\.app|>>> dev\.trainchat\.app <<<'
status=0
stage="adb_start"
logcat_dumped=0

run_adb() {
  timeout --kill-after=5s "${adb_timeout}s" adb -s "$serial" "$@"
}

dump_filtered_logcat() {
  local out="$results_dir/logcat-filtered.txt"
  if run_adb logcat -d -b main -b system -b crash -b events -v threadtime > "$results_dir/logcat-raw.txt" 2>/dev/null; then
    grep -Ei 'dev\.trainchat\.app|TrainChat|trainchat|AndroidRuntime|am_crash|am_anr|TestRunner|Instrumentation' \
      "$results_dir/logcat-raw.txt" > "$out" || true
  else
    : > "$out"
  fi
  rm -f "$results_dir/logcat-raw.txt"
  logcat_dumped=1
}

collect_diagnostics() {
  status=$?
  trap - EXIT
  if [[ -d "$debug_results" ]]; then
    mkdir -p "$results_dir/test-results"
    cp -R "$debug_results/." "$results_dir/test-results/" 2>/dev/null || true
  fi
  if [[ "$logcat_dumped" == 0 ]] && command -v adb >/dev/null 2>&1 && [[ -d "$results_dir" ]]; then
    dump_filtered_logcat || true
  fi
  crash_detected=0
  if [[ -f "$results_dir/logcat-filtered.txt" ]] && grep -Eq "$crash_pattern" "$results_dir/logcat-filtered.txt"; then
    crash_detected=1
  fi
  {
    echo "api_level=$api_level"
    echo "serial=$serial"
    echo "package=$package_name"
    echo "started_at=$started_at"
    if command -v adb >/dev/null 2>&1; then
      echo "actual_api=$(run_adb shell getprop ro.build.version.sdk 2>/dev/null | tr -d '\r' || true)"
      echo "abi=$(run_adb shell getprop ro.product.cpu.abi 2>/dev/null | tr -d '\r' || true)"
      echo "boot_completed=$(run_adb shell getprop sys.boot_completed 2>/dev/null | tr -d '\r' || true)"
      echo "free_data_kib=$(run_adb shell df -k /data 2>/dev/null | awk 'NR == 2 { print $4 }' | tr -d '\r' || true)"
    fi
    echo "stage=$stage"
    echo "crash_detected=$crash_detected"
    echo "exit_code=$status"
  } > "$results_dir/device.txt"

  if (( status != 0 )); then
    if command -v adb >/dev/null 2>&1; then
      run_adb exec-out screencap -p > "$results_dir/failure.png" 2>/dev/null || true
    fi
  fi
  exit "$status"
}
trap collect_diagnostics EXIT

stage="avd_boot"
if ! state="$(run_adb get-state 2>/dev/null | tr -d '\r')"; then
  echo "ADB serial $serial is unavailable or did not answer within ${adb_timeout}s" >&2
  exit 23
fi
if [[ "$state" != "device" ]]; then
  echo "ADB serial $serial is not ready (state: ${state:-empty})" >&2
  exit 23
fi

booted=""
deadline=$((SECONDS + boot_timeout))
while (( SECONDS < deadline )); do
  booted="$(run_adb shell getprop sys.boot_completed 2>/dev/null | tr -d '\r' || true)"
  if [[ "$booted" == "1" ]]; then break; fi
  sleep 1
done
if [[ "$booted" != "1" ]]; then
  echo "AVD $serial did not boot within ${boot_timeout} seconds" >&2
  exit 20
fi

stage="pm_ready"
if ! run_adb shell pm path android >/dev/null 2>&1; then
  echo "Package Manager on $serial did not answer" >&2
  exit 20
fi

stage="api_check"
actual_api="$(run_adb shell getprop ro.build.version.sdk 2>/dev/null | tr -d '\r' || true)"
if [[ "$actual_api" != "$api_level" ]]; then
  echo "expected API $api_level AVD on $serial, got '${actual_api:-missing}'" >&2
  exit 24
fi

stage="abi_check"
abi="$(run_adb shell getprop ro.product.cpu.abi 2>/dev/null | tr -d '\r' || true)"
if [[ "$abi" != "x86_64" ]]; then
  echo "expected x86_64 AVD on $serial, got '${abi:-missing}'" >&2
  exit 21
fi

stage="free_space"
free_data_kib="$(run_adb shell df -k /data 2>/dev/null | awk 'NR == 2 { print $4 }' | tr -d '\r' || true)"
if [[ ! "$free_data_kib" =~ ^[0-9]+$ || "$free_data_kib" -lt 500000 ]]; then
  echo "AVD $serial has less than 500000 KiB free under /data (reported: ${free_data_kib:-missing})" >&2
  exit 22
fi

stage="native_build"
bash scripts/build-android.sh debug

stage="instrumentation"
rm -rf "$debug_results"
: > "$marker"
run_adb logcat -b all -c >/dev/null 2>&1 || true

set +e
(cd android && timeout --kill-after=10s "$gradle_timeout" bash ./gradlew :app:connectedDebugAndroidTest --no-daemon --console=plain)
gradle_status=$?
set -e
if (( gradle_status != 0 )); then
  echo "Gradle connectedDebugAndroidTest failed with exit code $gradle_status on serial $serial" >&2
  exit "$gradle_status"
fi

stage="logcat"
dump_filtered_logcat

stage="report_validation"
if ! report_output="$(python tools/check_android_test_results.py "$debug_results" \
  --serial "$serial" --package "$package_name" --newer-than "$marker" 2>&1)"; then
  echo "$report_output" >&2
  echo "Instrumentation report validation failed for serial $serial" >&2
  exit 25
fi
echo "$report_output"
executed_tests="$(printf '%s\n' "$report_output" | sed -n 's/^Android instrumentation: \([0-9][0-9]*\) executed tests.*/\1/p' | head -n1)"
if [[ ! "$executed_tests" =~ ^[0-9]+$ || "$executed_tests" -le 0 ]]; then
  echo "Could not determine the executed test count for serial $serial" >&2
  exit 25
fi

stage="runner_check"
started_count="$(grep -cE 'TestRunner: started: .*\(dev\.trainchat\.app\.' "$results_dir/logcat-filtered.txt" || true)"
finished_count="$(grep -cE 'TestRunner: finished: .*\(dev\.trainchat\.app\.' "$results_dir/logcat-filtered.txt" || true)"
if (( started_count < executed_tests || finished_count < executed_tests )); then
  echo "AndroidJUnitRunner did not confirm $executed_tests executed test(s) on $serial (started=$started_count finished=$finished_count)" >&2
  exit 27
fi

stage="crash_check"
if grep -Eq "$crash_pattern" "$results_dir/logcat-filtered.txt"; then
  echo "Target process dev.trainchat.app crashed or ANR during instrumentation on $serial" >&2
  grep -E "$crash_pattern" "$results_dir/logcat-filtered.txt" >&2 || true
  exit 26
fi

stage="done"
echo "Rust instrumentation passed on API $api_level serial $serial: $executed_tests executed test(s)"
