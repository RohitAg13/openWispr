#!/usr/bin/env bash
# Cross-compile the tinyasr JNI shim for Android arm64 and drop the .so where Gradle
# packages it. Run this once after checkout, and again whenever native/ or the pinned
# tinyasr rev changes; the .so is gitignored (25+ MB of generated object code does not
# belong in git — see android/mlc4j for why).
#
#   ./build-native.sh
#
# Requires: rustup target add aarch64-linux-android, and an Android NDK (r27+ for the
# 16 KB ELF alignment Play requires; we pin the same r29 the :llm module uses).
set -euo pipefail
cd "$(dirname "$0")"

NDK_VERSION="${NDK_VERSION:-29.0.13113456}"
NDK="${ANDROID_NDK_HOME:-${ANDROID_HOME:-$HOME/Library/Android/sdk}/ndk/$NDK_VERSION}"
API="${ANDROID_API:-24}"   # matches the :tinyasr module's minSdk

[ -d "$NDK" ] || { echo "NDK not found at $NDK (set ANDROID_NDK_HOME)" >&2; exit 1; }

HOST="darwin-x86_64"
[ "$(uname -s)" = "Linux" ] && HOST="linux-x86_64"
TC="$NDK/toolchains/llvm/prebuilt/$HOST/bin"
CLANG="$TC/aarch64-linux-android$API-clang"
[ -x "$CLANG" ] || { echo "clang not found: $CLANG" >&2; exit 1; }

rustup target add aarch64-linux-android >/dev/null 2>&1 || true

echo "building tinyasr_jni for aarch64-linux-android (API $API, NDK $NDK_VERSION)"
cd native
CARGO_TARGET_AARCH64_LINUX_ANDROID_LINKER="$CLANG" \
CC_aarch64_linux_android="$CLANG" \
AR_aarch64_linux_android="$TC/llvm-ar" \
RUSTFLAGS="-C link-arg=-Wl,-z,max-page-size=16384" \
  cargo build --release --target aarch64-linux-android

SO="target/aarch64-linux-android/release/libtinyasr_jni.so"
[ -f "$SO" ] || { echo "build produced no $SO" >&2; exit 1; }

DEST="../src/main/jniLibs/arm64-v8a"
mkdir -p "$DEST"
cp "$SO" "$DEST/libtinyasr_jni.so"
echo "-> $DEST/libtinyasr_jni.so ($(du -h "$DEST/libtinyasr_jni.so" | cut -f1))"

# Play rejects native code that is not 16 KB aligned. Verify rather than trust the flag.
if command -v "$TC/llvm-readelf" >/dev/null; then
  if "$TC/llvm-readelf" -l "$DEST/libtinyasr_jni.so" | grep -q 'LOAD.*0x4000'; then
    echo "16 KB ELF alignment: OK"
  else
    echo "WARNING: could not confirm 16 KB segment alignment" >&2
  fi
fi
