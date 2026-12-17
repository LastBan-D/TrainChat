#!/usr/bin/env bash
# Сборка Android-приложения TrainChat (Rust + Slint + тонкая Java-оболочка).
#
# Требования:
#   - Rust с целями aarch64-linux-android и x86_64-linux-android, cargo-ndk;
#   - Android SDK (platform android-36, build-tools 37.0.0);
#   - Android NDK 28.2.13676358;
#   - JDK 21.
#
# Переменные окружения можно переопределить:
#   ANDROID_HOME, ANDROID_NDK_ROOT, JAVA_HOME (если не задан — Gradle ищет
#   java в PATH), ANDROID_PLATFORM, ANDROID_BUILD_TOOLS_VERSION.
#
# Использование:
#   scripts/build-android.sh [debug|release]
set -euo pipefail

MODE="${1:-debug}"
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

export ANDROID_HOME="$(to_mixed "${ANDROID_HOME:-C:/Android/Sdk}")"
export ANDROID_SDK_ROOT="$ANDROID_HOME"
export ANDROID_NDK_ROOT="$(to_mixed "${ANDROID_NDK_ROOT:-$ANDROID_HOME/ndk/28.2.13676358}")"
export ANDROID_NDK_HOME="$ANDROID_NDK_ROOT"
export ANDROID_PLATFORM="${ANDROID_PLATFORM:-android-36}"
export ANDROID_BUILD_TOOLS_VERSION="${ANDROID_BUILD_TOOLS_VERSION:-37.0.0}"
export ANDROID_JAR="${ANDROID_JAR:-$ANDROID_HOME/platforms/$ANDROID_PLATFORM/android.jar}"
export ANDROID_D8_JAR="${ANDROID_D8_JAR:-$ANDROID_HOME/build-tools/$ANDROID_BUILD_TOOLS_VERSION/lib/d8.jar}"
if [ -n "${JAVA_HOME:-}" ]; then
    export JAVA_HOME="$(to_mixed "$JAVA_HOME")"
    export PATH="$(to_unix "$JAVA_HOME")/bin:$PATH"
fi
export PATH="$HOME/.cargo/bin:$PATH"

JNI_DIR="$ROOT/android/app/src/main/jniLibs"
mkdir -p "$JNI_DIR"

if [ "$MODE" = "release" ]; then
    cargo ndk -t arm64-v8a -t x86_64 --platform 26 -o "$JNI_DIR" \
        build --release --lib -p trainchat-app
    (cd "$ROOT/android" && ./gradlew assembleRelease)
else
    cargo ndk -t arm64-v8a -t x86_64 --platform 26 -o "$JNI_DIR" \
        build --lib -p trainchat-app
    (cd "$ROOT/android" && ./gradlew assembleDebug)
fi

echo "Готово. APK:"
find "$ROOT/android/app/build/outputs/apk" -name "*.apk" -print
