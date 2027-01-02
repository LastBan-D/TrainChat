#!/usr/bin/env bash
# Проверка release APK до публикации.
# Использование:
#   verify-release-apk.sh <apk> [--version-code N] [--version-name X.Y.Z]
#                         [--cert-sha256 HEX] [--apk-sha256 HEX] [--cn NAME]
# --cert-sha256 обязателен для production-APK (CN=TrainChat). Без него
# разрешена только проверка временного CI-ключа (например, --cn "TrainChat CI"):
# в этом режиме проверяются лишь наличие подписи и CN.
set -euo pipefail

usage() {
  sed -n '2,7p' "$0"
  exit 2
}

[ "$#" -ge 1 ] || usage
apk=$1
shift
version_code=""
version_name=""
cert_sha256=""
expected_apk_sha256=""
expected_cn="TrainChat"

while [ "$#" -gt 0 ]; do
  case "$1" in
    --version-code) version_code=${2:-}; shift 2 ;;
    --version-name) version_name=${2:-}; shift 2 ;;
    --cert-sha256) cert_sha256=${2:-}; shift 2 ;;
    --apk-sha256) expected_apk_sha256=${2:?missing APK SHA-256}; shift 2 ;;
    --cn) expected_cn=${2:-}; shift 2 ;;
    *) usage ;;
  esac
done

[ -s "$apk" ] || { echo "APK не найден или пуст: $apk" >&2; exit 1; }
if [ -z "$cert_sha256" ] && [ "$expected_cn" = "TrainChat" ]; then
  echo "Для production-релиза обязателен --cert-sha256 (CN=TrainChat)" >&2
  exit 1
fi
apk_sha256=$(sha256sum "$apk" | awk '{print $1}')
if [ -n "$expected_apk_sha256" ] && [ "$apk_sha256" != "$expected_apk_sha256" ]; then
  echo "SHA-256 APK не совпал с приёмкой" >&2
  exit 1
fi
sdk=${ANDROID_HOME:-${ANDROID_SDK_ROOT:-}}
[ -n "$sdk" ] || { echo "Не задан ANDROID_HOME/ANDROID_SDK_ROOT" >&2; exit 1; }
build_tools="$sdk/build-tools/37.0.0"
[ -d "$build_tools" ] || { echo "Нет build-tools 37.0.0: $build_tools" >&2; exit 1; }

apksigner="$build_tools/apksigner"
[ -f "$apksigner" ] || apksigner="$build_tools/apksigner.bat"
aapt2="$build_tools/aapt2"
[ -f "$aapt2" ] || aapt2="$build_tools/aapt2.exe"
[ -f "$apksigner" ] || { echo "apksigner не найден в $build_tools" >&2; exit 1; }
[ -f "$aapt2" ] || { echo "aapt2 не найден в $build_tools" >&2; exit 1; }

tmp=$(mktemp -d)
trap 'rm -rf "$tmp"' EXIT

signature="$tmp/signature.txt"
"$apksigner" verify --verbose --print-certs --min-sdk-version 31 "$apk" >"$signature"
grep -qx 'Verifies' "$signature" || { echo "APK не прошёл проверку подписи" >&2; cat "$signature" >&2; exit 1; }
grep -q 'Verified using v3 scheme (APK Signature Scheme v3): true' "$signature" \
  || { echo "Нет подписи по схеме v3" >&2; exit 1; }
grep -q "certificate DN: .*CN=$expected_cn\\(,\\|$\\)" "$signature" \
  || { echo "Сертификат не содержит CN=$expected_cn" >&2; grep 'certificate DN' "$signature" >&2; exit 1; }

actual_digest=$(grep -m1 'certificate SHA-256 digest:' "$signature" | awk '{print $NF}' | tr 'A-F' 'a-f')
[ -n "$actual_digest" ] || { echo "Не удалось прочитать SHA-256 сертификата" >&2; exit 1; }
if [ -n "$cert_sha256" ]; then
  expected_digest=$(printf '%s' "$cert_sha256" | tr 'A-F' 'a-f')
  [ "$actual_digest" = "$expected_digest" ] \
    || { echo "SHA-256 сертификата не совпал: ожидался $expected_digest, получен $actual_digest" >&2; exit 1; }
fi

badging=$("$aapt2" dump badging "$apk")
package_line=$(printf '%s\n' "$badging" | grep -m1 "^package: ")
printf '%s\n' "$package_line" | grep -q "^package: name='dev.trainchat' " \
  || { echo "applicationId APK должен быть dev.trainchat" >&2; exit 1; }
actual_code=$(printf '%s\n' "$package_line" | sed -n "s/.*versionCode='\\([^']*\\)'.*/\\1/p")
actual_name=$(printf '%s\n' "$package_line" | sed -n "s/.*versionName='\\([^']*\\)'.*/\\1/p")
[ -n "$actual_code" ] && [ -n "$actual_name" ] || { echo "Не удалось определить версию APK" >&2; exit 1; }
if [ -n "$version_code" ]; then
  [ "$actual_code" = "$version_code" ] \
    || { echo "versionCode не совпал: ожидался $version_code, получен $actual_code" >&2; exit 1; }
fi
if [ -n "$version_name" ]; then
  [ "$actual_name" = "$version_name" ] \
    || { echo "versionName не совпал: ожидался $version_name, получен $actual_name" >&2; exit 1; }
fi
printf '%s\n' "$badging" | grep -q "^minSdkVersion:'31'$" \
  || { echo "minSdkVersion APK не равен 31" >&2; exit 1; }
printf '%s\n' "$badging" | grep -q "^targetSdkVersion:'36'$" \
  || { echo "targetSdkVersion APK не равен 36" >&2; exit 1; }
if printf '%s\n' "$badging" | grep -q 'application-debuggable'; then
  echo "APK debuggable" >&2; exit 1
fi

manifest=$("$aapt2" dump xmltree --file AndroidManifest.xml "$apk")
if printf '%s\n' "$manifest" | grep -q 'E: profileable'; then
  echo "APK profileable: release не должен разрешать профилирование" >&2; exit 1
fi
printf '%s\n' "$manifest" | grep -q 'android:allowBackup(0x01010280)=false' \
  || { echo "allowBackup должен быть false" >&2; exit 1; }

permissions=$("$aapt2" dump permissions "$apk" | sed -n "s/^uses-permission: name='\([^']*\)'.*/\1/p" | LC_ALL=C sort)
if [ "$actual_code" -ge 43 ]; then
  expected_permissions=$(cat <<'EOF'
android.permission.ACCESS_NETWORK_STATE
android.permission.BLUETOOTH_ADVERTISE
android.permission.BLUETOOTH_CONNECT
android.permission.BLUETOOTH_SCAN
android.permission.CAMERA
android.permission.FOREGROUND_SERVICE
android.permission.FOREGROUND_SERVICE_MEDIA_PLAYBACK
android.permission.FOREGROUND_SERVICE_SPECIAL_USE
android.permission.INTERNET
android.permission.POST_NOTIFICATIONS
android.permission.READ_EXTERNAL_STORAGE
android.permission.READ_MEDIA_VIDEO
android.permission.READ_MEDIA_VISUAL_USER_SELECTED
android.permission.WAKE_LOCK
dev.trainchat.DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION
EOF
)
else
  expected_permissions=$(cat <<'EOF'
android.permission.ACCESS_COARSE_LOCATION
android.permission.ACCESS_FINE_LOCATION
android.permission.ACCESS_NETWORK_STATE
android.permission.ACCESS_WIFI_STATE
android.permission.CAMERA
android.permission.CHANGE_NETWORK_STATE
android.permission.CHANGE_WIFI_STATE
android.permission.FOREGROUND_SERVICE
android.permission.FOREGROUND_SERVICE_MEDIA_PLAYBACK
android.permission.FOREGROUND_SERVICE_SPECIAL_USE
android.permission.INTERNET
android.permission.NEARBY_WIFI_DEVICES
android.permission.POST_NOTIFICATIONS
android.permission.READ_EXTERNAL_STORAGE
android.permission.READ_MEDIA_VIDEO
android.permission.READ_MEDIA_VISUAL_USER_SELECTED
dev.trainchat.DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION
EOF
)
fi
if [ "$permissions" != "$expected_permissions" ]; then
  echo "Разрешения APK отличаются от утверждённого списка" >&2
  diff -u <(printf '%s\n' "$expected_permissions") <(printf '%s\n' "$permissions") >&2
  exit 1
fi

size=$(wc -c <"$apk" | tr -d ' ')
printf 'APK: %s\n' "$apk"
printf 'versionCode=%s versionName=%s minSdk=31\n' "$actual_code" "$actual_name"
printf 'certificate CN=%s SHA-256=%s\n' "$expected_cn" "$actual_digest"
android_permission_count=16
if [ "$actual_code" -ge 43 ]; then android_permission_count=14; fi
printf 'permissions=%s Android + 1 app permission\n' "$android_permission_count"
printf 'size=%s bytes\n' "$size"
printf 'APK SHA-256=%s\n' "$apk_sha256"
