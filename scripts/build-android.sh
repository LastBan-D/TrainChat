#!/usr/bin/env bash
# Сборка Android-приложения TrainChat (Rust + Slint + тонкая Java-оболочка).
#
# Требования:
#   - Rust с целями aarch64-linux-android и x86_64-linux-android, cargo-ndk;
#   - Android SDK (platform android-36, build-tools 37.0.0);
#   - Android NDK 30.0.16248370 (required by Slint's Skia 0.157 libc++ ABI);
#   - JDK 21.
#
# Переменные окружения можно переопределить:
#   ANDROID_HOME, ANDROID_NDK_ROOT, JAVA_HOME (если не задан — Gradle ищет
#   java в PATH), ANDROID_PLATFORM (compileSdk), ANDROID_MIN_SDK (minSdk),
#   ANDROID_BUILD_TOOLS_VERSION, RUST_TOOLCHAIN (по умолчанию 1.96).
# Если ANDROID_HOME не задан: Windows — C:/Android/Sdk, прочие — ~/Android/Sdk.
#
# Использование:
#   scripts/build-android.sh [debug|release]
set -euo pipefail

if [ "$#" -gt 1 ]; then
    echo "Скрипт принимает не более одного аргумента: debug или release" >&2
    exit 2
fi
MODE="${1:-debug}"
RUST_TOOLCHAIN="${RUST_TOOLCHAIN:-1.96}"
case "$MODE" in
    debug|release) ;;
    *)
        echo "Неизвестный режим сборки: $MODE (допустимы debug и release)" >&2
        exit 2
        ;;
esac
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
cd "$ROOT"

to_unix() {
    if command -v cygpath >/dev/null 2>&1; then
        cygpath -u "$1"
    else
        printf '%s' "$1"
    fi
}

# build.rs у Slint (android-build) на Windows хочет пути вида C:/..., а не /c/...
to_mixed() {
    if command -v cygpath >/dev/null 2>&1; then
        cygpath -m "$1"
    else
        printf '%s' "$1"
    fi
}

sdk="${ANDROID_HOME:-${ANDROID_SDK_ROOT:-}}"
if [ -z "$sdk" ]; then
    if command -v cygpath >/dev/null 2>&1; then
        sdk="C:/Android/Sdk"
    else
        sdk="$HOME/Android/Sdk"
    fi
fi
if [ ! -d "$sdk" ]; then
    echo "Android SDK не найден: $sdk (задайте ANDROID_HOME)" >&2
    exit 1
fi
export ANDROID_HOME="$(to_mixed "$sdk")"
export ANDROID_SDK_ROOT="$ANDROID_HOME"
export ANDROID_NDK_ROOT="$(to_mixed "${ANDROID_NDK_ROOT:-$ANDROID_HOME/ndk/30.0.16248370}")"
export ANDROID_NDK_HOME="$ANDROID_NDK_ROOT"
export ANDROID_NDK="$ANDROID_NDK_ROOT"
export ANDROID_PLATFORM="${ANDROID_PLATFORM:-android-36}"
export ANDROID_MIN_SDK="${ANDROID_MIN_SDK:-31}"
export ANDROID_BUILD_TOOLS_VERSION="${ANDROID_BUILD_TOOLS_VERSION:-37.0.0}"
export ANDROID_JAR="${ANDROID_JAR:-$ANDROID_HOME/platforms/$ANDROID_PLATFORM/android.jar}"
export ANDROID_D8_JAR="${ANDROID_D8_JAR:-$ANDROID_HOME/build-tools/$ANDROID_BUILD_TOOLS_VERSION/lib/d8.jar}"
if [ -n "${JAVA_HOME:-}" ]; then
    export JAVA_HOME="$(to_mixed "$JAVA_HOME")"
    export PATH="$(to_unix "$JAVA_HOME")/bin:$PATH"
fi
export PATH="$HOME/.cargo/bin:$PATH"

JNI_DIR="$ROOT/android/app/src/main/jniLibs"
BUILD_JNI_DIR="$ROOT/android/app/build/rust-jni/$MODE"
rm -rf "$BUILD_JNI_DIR"
mkdir -p "$BUILD_JNI_DIR"

if [ "$MODE" = "release" ]; then
    cargo "+$RUST_TOOLCHAIN" ndk --link-libcxx-shared -t arm64-v8a -t x86_64 --platform "$ANDROID_MIN_SDK" -o "$BUILD_JNI_DIR" \
        build --locked --release --lib -p trainchat-app
else
    cargo "+$RUST_TOOLCHAIN" ndk --link-libcxx-shared -t arm64-v8a -t x86_64 --platform "$ANDROID_MIN_SDK" -o "$BUILD_JNI_DIR" \
        build --locked --lib -p trainchat-app
fi

# Only install the ABI outputs produced in this invocation. This prevents a
# previous mode, ABI, or NDK build from surviving in the APK input directory.
rm -rf "$JNI_DIR"
mkdir -p "$JNI_DIR"
cp -a "$BUILD_JNI_DIR"/. "$JNI_DIR"/

if [ "$MODE" = "release" ]; then
    (cd "$ROOT/android" && bash ./gradlew assembleRelease)
else
    (cd "$ROOT/android" && bash ./gradlew assembleDebug)
fi

echo "Готово. APK:"
find "$ROOT/android/app/build/outputs/apk" -name "*.apk" -print
