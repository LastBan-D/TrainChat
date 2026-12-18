#!/usr/bin/env bash
set -Eeuo pipefail

api_level="${1:?usage: rust-android-instrumentation-ci.sh API_LEVEL}"
case "$api_level" in
  31|36) ;;
  *) echo "unsupported Android API level: $api_level" >&2; exit 2 ;;
esac

results_dir=".github/artifacts/android-api${api_level}"
mkdir -p "$results_dir"
serial="${ANDROID_SERIAL:-emulator-5554}"
status=0
stage="avd_boot"

collect_diagnostics() {
  status=$?
  trap - EXIT
  if [[ -d android/app/build/outputs/androidTest-results/connected/debug ]]; then
    mkdir -p "$results_dir/test-results"
    cp -R android/app/build/outputs/androidTest-results/connected/debug/. "$results_dir/test-results/"
  fi
  {
    echo "api_level=$api_level"
    echo "serial=$serial"
    echo "package=dev.trainchat.app"
    echo "abi=$(adb -s "$serial" shell getprop ro.product.cpu.abi 2>/dev/null | tr -d '\r' || true)"
    echo "boot_completed=$(adb -s "$serial" shell getprop sys.boot_completed 2>/dev/null | tr -d '\r' || true)"
    echo "free_data_kib=$(adb -s "$serial" shell df -k /data 2>/dev/null | awk 'NR == 2 { print $4 }' | tr -d '\r' || true)"
    echo "stage=$stage"
    echo "exit_code=$status"
  } > "$results_dir/device.txt"

  if (( status != 0 )); then
    adb -s "$serial" logcat -d -v threadtime 2>/dev/null \
      | grep -Ei 'TrainChat|trainchat|AndroidRuntime|am_crash|am_anr|Instrumentation' \
      > "$results_dir/logcat-filtered.txt" || true
    adb -s "$serial" exec-out screencap -p > "$results_dir/failure.png" 2>/dev/null || true
  fi
  exit "$status"
}
trap collect_diagnostics EXIT

adb wait-for-device
for _ in $(seq 1 180); do
  booted="$(adb -s "$serial" shell getprop sys.boot_completed 2>/dev/null | tr -d '\r')"
  if [[ "$booted" == "1" ]]; then break; fi
  sleep 1
done
[[ "${booted:-}" == "1" ]] || { echo "AVD did not boot within 180 seconds" >&2; exit 20; }
adb -s "$serial" shell pm path android >/dev/null
abi="$(adb -s "$serial" shell getprop ro.product.cpu.abi | tr -d '\r')"
[[ "$abi" == "x86_64" ]] || { echo "expected x86_64 AVD, got $abi" >&2; exit 21; }
free_data_kib="$(adb -s "$serial" shell df -k /data | awk 'NR == 2 { print $4 }' | tr -d '\r')"
[[ "$free_data_kib" =~ ^[0-9]+$ && "$free_data_kib" -ge 500000 ]] || {
  echo "AVD has less than 500000 KiB free under /data (reported: ${free_data_kib:-missing})" >&2
  exit 22
}

stage="native_build"
bash scripts/build-android.sh debug
stage="instrumentation"
(cd android && timeout 45m bash ./gradlew :app:connectedDebugAndroidTest --no-daemon --console=plain)
stage="report_validation"
python tools/check_android_test_results.py android/app/build/outputs/androidTest-results/connected/debug
stage="logcat"
adb -s "$serial" logcat -d -v threadtime \
  | grep -Ei 'TrainChat|trainchat|AndroidRuntime|am_crash|am_anr|Instrumentation' \
  > "$results_dir/logcat-filtered.txt" || true
