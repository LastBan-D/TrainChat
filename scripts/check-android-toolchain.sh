#!/usr/bin/env bash
# Verify the Android build tools against D-05 before producing an APK.
set -euo pipefail

fail() {
    echo "Android toolchain mismatch: $*" >&2
    exit 1
}

sdk="${ANDROID_HOME:-${ANDROID_SDK_ROOT:-}}"
[ -n "$sdk" ] || fail "ANDROID_HOME/ANDROID_SDK_ROOT is not set"

rust_toolchain="${RUST_TOOLCHAIN:-1.96}"
rust_version="$(rustc +"$rust_toolchain" --version)"
[[ "$rust_version" == rustc\ 1.96.* ]] || fail "expected Rust 1.96, got $rust_version"

ndk_cargo_version="$(cargo +"$rust_toolchain" ndk --version)"
[ "$ndk_cargo_version" = "cargo-ndk 4.1.2" ] \
    || fail "expected cargo-ndk 4.1.2, got $ndk_cargo_version"

java_version="$(java -version 2>&1 | head -n 1)"
[[ "$java_version" == *'version "21.'* ]] || fail "expected JDK 21, got $java_version"

grep -q '^Pkg.Revision[[:space:]]*=[[:space:]]*30\.0\.16248370$' \
    "$sdk/ndk/30.0.16248370/source.properties" \
    || fail "NDK 30.0.16248370 is missing or has a different revision"
grep -q '^Pkg.Revision[[:space:]]*=[[:space:]]*37\.0\.0$' \
    "$sdk/build-tools/37.0.0/source.properties" \
    || fail "build-tools 37.0.0 is missing or has a different revision"
[ -s "$sdk/platforms/android-36/android.jar" ] \
    || fail "Android platform 36 is missing"

printf 'Rust: %s\n' "$rust_version"
printf 'cargo-ndk: %s\n' "$ndk_cargo_version"
printf 'Java: %s\n' "$java_version"
printf 'Android SDK: platform 36, build-tools 37.0.0, NDK 30.0.16248370\n'
