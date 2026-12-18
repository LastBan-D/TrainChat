#!/usr/bin/env bash
# Reject APKs with a missing or stale Rust ABI/runtime library.
set -euo pipefail

apk="${1:?usage: verify-android-apk-libs.sh <apk>}"
[ -s "$apk" ] || { echo "APK not found or empty: $apk" >&2; exit 1; }
command -v unzip >/dev/null 2>&1 || { echo 'unzip is required' >&2; exit 1; }

entries="$(unzip -Z1 "$apk" | awk '/^lib\/[^/]+\/[^/]+\.so$/')"
for abi in arm64-v8a x86_64; do
    for library in libtrainchat_app.so libc++_shared.so; do
        entry="lib/$abi/$library"
        grep -Fqx "$entry" <<< "$entries" \
            || { echo "APK is missing $entry: $apk" >&2; exit 1; }
    done
done

unexpected_abis="$(printf '%s\n' "$entries" | awk -F/ 'NF == 3 && $2 != "arm64-v8a" && $2 != "x86_64" { print $2 }' | sort -u)"
[ -z "$unexpected_abis" ] \
    || { echo "APK contains unexpected native ABIs: $unexpected_abis" >&2; exit 1; }

printf 'Verified native libraries in %s:\n%s\n' "$apk" "$entries"
