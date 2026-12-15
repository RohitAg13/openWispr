#!/usr/bin/env bash
# Run the IME spike: make OpenWispr the active keyboard for a few minutes and find out whether
# commitText lands in the apps that defeat the accessibility service.
#
# This is the gate on the whole keyboard plan. The case for becoming a keyboard is that
# insertion stops being an inference about someone else's view hierarchy and becomes an API
# call on a connection the system handed us. That is cheap to test and expensive to assume, so
# it gets tested before the weeks of refactoring that depend on it.
#
# Debug builds only — the spike service is declared in app/src/debug, so it cannot reach a
# release build and users can never install a half-built keyboard.
#
# Usage: tools/ime-spike/run.sh
#
# Your keyboard is restored when this script exits, including on ctrl-c. If something kills it
# harder than that, the spike has a "Switch keyboard" button, and Settings -> Language & input
# always works.
set -euo pipefail

IME=com.voicerewriter/.ImeSpikeService
cd "$(dirname "$0")/../../android"
export JAVA_HOME="${JAVA_HOME:-/Applications/Android Studio.app/Contents/jbr/Contents/Home}"

adb get-state >/dev/null 2>&1 || { echo "no device: plug the phone in and unlock it"; exit 1; }

PREV="$(adb shell settings get secure default_input_method | tr -d '\r')"
case "$PREV" in
  null|"") echo "could not read the current keyboard — refusing to switch, since there would be nothing to go back to"; exit 1 ;;
esac
echo "current keyboard: $PREV"

restore() {
  echo
  echo "restoring your keyboard: $PREV"
  # Best effort by design: this runs from a trap, so a failure here must not mask the exit
  # code of whatever went wrong, but it must also never be silent — being left on a keyboard
  # with no letters is the one outcome the script owes you a warning about.
  adb shell ime set "$PREV" >/dev/null 2>&1 \
    || echo "FAILED to restore. Fix it in Settings -> Language & input, or: adb shell ime set $PREV"
  adb shell ime disable "$IME" >/dev/null 2>&1 || true
}
trap restore EXIT

# assemble + `adb install -r` rather than a Gradle install task, for the same reason
# tools/device-test/run.sh does it: nothing in this flow may uninstall com.voicerewriter. The
# debug build shares its applicationId with the Play build, so an uninstall wipes the real
# app's models, settings and API keys. That has happened once (11 Dec 2026). Not again.
echo "building and installing the debug build..."
./gradlew :app:assembleDebug -q
adb install -r app/build/outputs/apk/debug/app-debug.apk >/dev/null

adb shell ime enable "$IME" >/dev/null
adb shell ime set "$IME" >/dev/null
echo "OpenWispr spike is now the active keyboard."

cat <<'INSTRUCTIONS'

WHAT TO DO, in each app below:
  1. tap the text field
  2. press "Probe connection"
  3. press "Commit sample text"
  4. LOOK AT THE FIELD — did the text appear?

  ChatGPT         does not expose its composer to accessibility (#103)
  Samsung Notes   never reports a focused editable field (#87) — needs a Samsung phone
  WeChat          #98
  Any normal field (Messages, Gmail) as a control, so a failure elsewhere means something

READING IT:
  commit returned=true AND text visible          -> pass, the keyboard plan holds
  commit connection=null                         -> the app refused us a connection
  commit returned=true AND NOTHING in the field   -> the result that sinks the plan:
                                                    the app takes the connection and drops
                                                    the text. This is what we are here for.

NOTE: "Probe connection" prints the text around your cursor to the log. Don't run it in a
field holding anything you would not want in a log file.

Press ctrl-c when you are done. Your keyboard comes back automatically.

Streaming the spike's log:
INSTRUCTIONS

adb logcat -c
adb logcat -s OW-IME-SPIKE
