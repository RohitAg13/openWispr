#!/usr/bin/env bash
# Run an instrumented test WITHOUT letting Gradle uninstall the app.
#
# `./gradlew :app:connectedDebugAndroidTest` uninstalls the app in teardown. The debug build
# shares `applicationId com.voicerewriter` with the Play build, so that uninstall wipes the real
# app's data directory: settings (including API keys), vocab.json, the correction corpus and
# every downloaded model — about 1.6GB of re-downloads. This happened on 11 Dec 2026.
#
# So: assemble with Gradle, install both APKs with plain `adb install -r` (which preserves data),
# and drive the run with `am instrument` directly.
#
# Usage: tools/device-test/run.sh com.voicerewriter.ParakeetDeviceTest
set -euo pipefail

CLASS="${1:?usage: run.sh <fully.qualified.TestClass[#method]>}"
cd "$(dirname "$0")/../../android"
export JAVA_HOME="${JAVA_HOME:-/Applications/Android Studio.app/Contents/jbr/Contents/Home}"
PKG=com.voicerewriter

./gradlew :app:assembleDebug :app:assembleDebugAndroidTest -q
adb install -r app/build/outputs/apk/debug/app-debug.apk >/dev/null
adb install -r app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk >/dev/null

# -w waits for completion; output (including println, via System.out) streams back here.
adb shell am instrument -w -r \
  -e class "$CLASS" \
  "$PKG.test/androidx.test.runner.AndroidJUnitRunner"
