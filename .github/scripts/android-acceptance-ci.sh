#!/usr/bin/env bash
# Приёмка Android на эмуляторе для одного из двух стеков.
# Использование: android-acceptance-ci.sh <api-level> <kotlin|rust>
#   kotlin — legacy-приложение dev.trainchat.debug/dev.trainchat.MainActivity:
#            gradle-тесты, process-death smoke, baseline profile, release smoke;
#   rust   — Rust + Slint приложение dev.trainchat.app/dev.trainchat.app.TrainChatActivity.
# Профиль обязателен: пакет, launcher и маркеры Home/Chat заданы в
# tools/process_death_smoke.py; APK сверяется через aapt2 до установки,
# установленный пакет на ANDROID_SERIAL — до force-stop.
set -euo pipefail

usage() {
  echo "Использование: $0 <api-level> <kotlin|rust>" >&2
  exit 2
}

[ "$#" -eq 2 ] || usage
api_level=$1
profile=$2

case "$profile" in
  kotlin|rust) ;;
  *)
    echo "Неизвестный профиль '$profile': ожидается kotlin или rust" >&2
    usage
    ;;
esac

if [ -z "${ANDROID_SERIAL:-}" ]; then
  echo "ANDROID_SERIAL не задан: для профиля '$profile' нужен явный serial эмулятора" >&2
  exit 2
fi

sdk="${ANDROID_HOME:-${ANDROID_SDK_ROOT:-}}"
aapt2="${AAPT2:-}"
if [ -z "$aapt2" ] && [ -n "$sdk" ]; then
  aapt2="$sdk/build-tools/37.0.0/aapt2"
  [ -f "$aapt2" ] || aapt2="$aapt2.exe"
fi

process_death_smoke() {
  if [ -n "$aapt2" ]; then
    python3 tools/process_death_smoke.py --aapt2 "$aapt2" "$@"
  else
    python3 tools/process_death_smoke.py "$@"
  fi
}

smoke_profile() {
  local profile_name=$1
  local apk=$2
  # До установки: applicationId и launcher APK обязаны принадлежать профилю.
  process_death_smoke --profile "$profile_name" --apk "$apk" --check-apk
  adb -s "$ANDROID_SERIAL" install -r "$apk"
  # До force-stop: на выбранном serial установлен именно этот пакет и версия APK.
  process_death_smoke --profile "$profile_name" --apk "$apk" --serial "$ANDROID_SERIAL"
}

run_kotlin() {
  # AGP 9.5.3 не может сериализовать navigationJsons в конфигурационный
  # кэш для androidTest — без флага задача падает до запуска тестов.
  bash ./gradlew :app:createDebugAndroidTestCoverageReport --no-daemon --no-configuration-cache
  test -f app/build/outputs/androidTest-results/connected/debug/test-result-exit-code.txt
  test "$(cat app/build/outputs/androidTest-results/connected/debug/test-result-exit-code.txt)" = "0"
  smoke_profile kotlin app/build/outputs/apk/debug/app-debug.apk
  if [ "$api_level" = "36" ]; then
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

    # Release verification on its own does not prove that the minified APK
    # installs and launches. Use a throwaway key and smoke it on API 36.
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
    adb -s "$ANDROID_SERIAL" install -r app/build/outputs/apk/release/app-release.apk
    adb -s "$ANDROID_SERIAL" shell pm path dev.trainchat | grep -q '^package:' \
      || { echo "Пакет dev.trainchat не установлен на $ANDROID_SERIAL" >&2; exit 1; }
    adb -s "$ANDROID_SERIAL" shell am force-stop dev.trainchat
    adb -s "$ANDROID_SERIAL" shell am start -W -n dev.trainchat/dev.trainchat.MainActivity | grep -q 'Status: ok'
    for attempt in $(seq 1 20); do
      if adb -s "$ANDROID_SERIAL" shell pidof dev.trainchat >/dev/null; then break; fi
      sleep 1
    done
    adb -s "$ANDROID_SERIAL" shell pidof dev.trainchat >/dev/null
  fi
}

run_rust() {
  # B01 подключит androidTest-задачу нового приложения; до неё профиль
  # проверяется на debug-APK, собранном scripts/build-android.sh debug.
  smoke_profile rust android/app/build/outputs/apk/debug/app-debug.apk
}

case "$profile" in
  kotlin) run_kotlin ;;
  rust) run_rust ;;
esac
