#!/usr/bin/env bash
# Проверка release APK Rust-приложения (dev.trainchat.app) до публикации.
# Использование:
#   verify-release-apk-rust.sh <apk> [--version-code N] [--version-name X.Y.Z]
#                             [--cert-sha256 HEX] [--cn NAME]
#                             [--min-permissions N]
# Без --cert-sha256 проверяется только наличие подписи и CN; для реального
# релиза отпечаток сертификата обязателен. Количество разрешений не
# хардкодится (оно отличается от старого Kotlin-приложения): можно задать
# только нижнюю границу через --min-permissions, список всегда печатается.
set -euo pipefail

usage() {
  sed -n '2,10p' "$0"
  exit 2
}

[ "$#" -ge 1 ] || usage
apk=$1
shift
version_code=""
version_name=""
cert_sha256=""
expected_cn="TrainChat"
min_permissions=""

while [ "$#" -gt 0 ]; do
  case "$1" in
    --version-code) version_code=${2:-}; shift 2 ;;
    --version-name) version_name=${2:-}; shift 2 ;;
    --cert-sha256) cert_sha256=${2:-}; shift 2 ;;
    --cn) expected_cn=${2:-}; shift 2 ;;
    --min-permissions) min_permissions=${2:-}; shift 2 ;;
    *) usage ;;
  esac
done

[ -s "$apk" ] || { echo "APK не найден или пуст: $apk" >&2; exit 1; }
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
actual_package=$(printf '%s\n' "$package_line" | sed -n "s/^package: name='\\([^']*\\)'.*/\\1/p")
[ "$actual_package" = "dev.trainchat.app" ] \
  || { echo "Ожидался пакет dev.trainchat.app, получен '$actual_package'" >&2; exit 1; }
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
if printf '%s\n' "$badging" | grep -q 'application-debuggable'; then
  echo "APK debuggable" >&2; exit 1
fi

manifest=$("$aapt2" dump xmltree --file AndroidManifest.xml "$apk")
if printf '%s\n' "$manifest" | grep -q 'E: profileable'; then
  echo "APK profileable: release не должен разрешать профилирование" >&2; exit 1
fi
printf '%s\n' "$manifest" | grep -q 'android:allowBackup(0x01010280)=false' \
  || { echo "allowBackup должен быть false" >&2; exit 1; }

permissions=$("$aapt2" dump permissions "$apk" | sed -n "s/^uses-permission: name='\\(android\\.permission\\.[^']*\\)'.*/\\1/p")
perm_count=$(printf '%s\n' "$permissions" | grep -c '^android\.permission\.' || true)
if [ -n "$min_permissions" ]; then
  [ "$perm_count" -ge "$min_permissions" ] \
    || { echo "Ожидалось не менее $min_permissions android.permission.*, получено $perm_count" >&2; exit 1; }
fi
if printf '%s\n' "$permissions" | grep -qx 'android.permission.WAKE_LOCK'; then
  echo "Лишнее разрешение WAKE_LOCK" >&2; exit 1
fi

size=$(wc -c <"$apk" | tr -d ' ')
apk_sha256=$(sha256sum "$apk" | awk '{print $1}')
printf 'APK: %s\n' "$apk"
printf 'package=%s versionCode=%s versionName=%s minSdk=31\n' "$actual_package" "$actual_code" "$actual_name"
printf 'certificate CN=%s SHA-256=%s\n' "$expected_cn" "$actual_digest"
printf 'permissions=%s:\n' "$perm_count"
printf '%s\n' "$permissions" | sed '/^$/d'
printf 'size=%s bytes\n' "$size"
printf 'APK SHA-256=%s\n' "$apk_sha256"
