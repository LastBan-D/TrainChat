#!/usr/bin/env bash
# Exercise build-android.sh argument validation and fail-safe JNI replacement
# without requiring an Android SDK or invoking a real Rust/Gradle build.
set -euo pipefail

repo="$(cd "$(dirname "$0")/../.." && pwd)"
tmp="$(mktemp -d)"
trap 'rm -rf "$tmp"' EXIT

fixture="$tmp/project"
home="$tmp/home"
mkdir -p "$fixture/scripts" "$fixture/android/app/src/main/jniLibs/old-abi" \
    "$fixture/android/app" "$home/.cargo/bin"
cp "$repo/scripts/build-android.sh" "$fixture/scripts/build-android.sh"
printf 'old-library\n' > "$fixture/android/app/src/main/jniLibs/old-abi/libold.so"

cat > "$home/.cargo/bin/cargo" <<'STUB'
#!/usr/bin/env bash
set -euo pipefail
args="$*"
printf '%s\n' "$args" >> "${CARGO_CALLS:?}"
[[ "$args" == *' --locked '* ]] || { echo 'cargo invocation is missing --locked' >&2; exit 81; }
out=''
previous=''
for arg in "$@"; do
    if [[ "$previous" == -o ]]; then out="$arg"; break; fi
    previous="$arg"
done
[[ -n "$out" ]] || { echo 'cargo invocation has no output directory' >&2; exit 83; }
mkdir -p "$out/arm64-v8a"
printf 'arm64\n' > "$out/arm64-v8a/libtrainchat_app.so"
if [[ "${FAKE_CARGO_FAIL_AFTER_ABI:-0}" == 1 ]]; then
    exit 82
fi
mkdir -p "$out/x86_64"
printf 'x86_64\n' > "$out/x86_64/libtrainchat_app.so"
STUB
chmod +x "$home/.cargo/bin/cargo"

cat > "$fixture/android/gradlew" <<'STUB'
#!/usr/bin/env bash
set -euo pipefail
printf '%s\n' "$*" >> "${GRADLE_CALLS:?}"
mkdir -p app/build/outputs/apk
STUB
chmod +x "$fixture/android/gradlew"

export HOME="$home"
export PATH="$home/.cargo/bin:$PATH"
export ANDROID_HOME="$tmp/sdk"
mkdir -p "$ANDROID_HOME"
export CARGO_CALLS="$tmp/cargo-calls"
export GRADLE_CALLS="$tmp/gradle-calls"

expect_exit() {
    expected="$1"
    shift
    set +e
    "$@" >/dev/null 2>&1
    actual=$?
    set -e
    [[ "$actual" -eq "$expected" ]] || {
        echo "expected exit $expected, got $actual: $*" >&2
        exit 1
    }
}

expect_exit 2 bash "$fixture/scripts/build-android.sh" invalid
expect_exit 2 bash "$fixture/scripts/build-android.sh" debug extra
[[ ! -e "$CARGO_CALLS" && ! -e "$GRADLE_CALLS" ]] || {
    echo 'invalid arguments reached Cargo or Gradle' >&2
    exit 1
}
[[ -s "$fixture/android/app/src/main/jniLibs/old-abi/libold.so" ]] || {
    echo 'invalid arguments changed existing JNI inputs' >&2
    exit 1
}

bash "$fixture/scripts/build-android.sh" >/dev/null
[[ -s "$fixture/android/app/src/main/jniLibs/arm64-v8a/libtrainchat_app.so" ]]
[[ -s "$fixture/android/app/src/main/jniLibs/x86_64/libtrainchat_app.so" ]]
[[ ! -e "$fixture/android/app/src/main/jniLibs/old-abi" ]]
grep -q 'assembleDebug' "$GRADLE_CALLS"
[[ "$(wc -l < "$CARGO_CALLS")" -eq 1 ]]

before="$(find "$fixture/android/app/src/main/jniLibs" -type f -print0 | sort -z | xargs -0 sha256sum | sha256sum)"
export FAKE_CARGO_FAIL_AFTER_ABI=1
expect_exit 82 bash "$fixture/scripts/build-android.sh" release
unset FAKE_CARGO_FAIL_AFTER_ABI
after="$(find "$fixture/android/app/src/main/jniLibs" -type f -print0 | sort -z | xargs -0 sha256sum | sha256sum)"
[[ "$before" == "$after" ]] || {
    echo 'failed native build changed JNI inputs' >&2
    exit 1
}
[[ "$(wc -l < "$GRADLE_CALLS")" -eq 1 ]] || {
    echo 'Gradle ran after the native build failed' >&2
    exit 1
}

echo 'build-android argument, --locked, variant, and failure-propagation checks passed'
