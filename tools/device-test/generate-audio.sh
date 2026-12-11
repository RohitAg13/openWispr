#!/usr/bin/env bash
# Generate the speech samples ParakeetDeviceTest decodes.
#
# The audio is NOT committed. It is macOS `say` output, and redistributing Apple's TTS voice
# output from a public repo is a licensing question nobody needs; generating it locally in two
# seconds avoids the question entirely. ParakeetDeviceTest skips its decode tests when the
# assets are absent, so a checkout without them still builds and runs.
#
# Requires macOS (`say`) and ffmpeg. The German voice is Anna — note that macOS lists eight more
# de_DE voices but ships none of them until downloaded, and an uninstalled voice renders a
# 4KB silent file rather than failing, so check output sizes if you add one.
#
# Usage: tools/device-test/generate-audio.sh
set -euo pipefail

OUT="$(cd "$(dirname "$0")/../.." && pwd)/android/app/src/androidTest/assets"
mkdir -p "$OUT"
TMP="$(mktemp -d)"
trap 'rm -rf "$TMP"' EXIT

mk() { # <name> <voice> <text>
  say -v "$2" -o "$TMP/$1.aiff" "$3"
  # Parakeet's feature extractor wants 16 kHz mono; `say` emits 22.05 kHz stereo AIFF.
  ffmpeg -nostdin -loglevel error -y -i "$TMP/$1.aiff" -ac 1 -ar 16000 -sample_fmt s16 "$OUT/$1.wav"
  local size; size=$(stat -f%z "$OUT/$1.wav")
  # A missing voice yields a header-only file. Catch it here rather than as an empty decode.
  if [ "$size" -lt 1000 ]; then
    echo "ERROR: $1.wav is ${size}B — voice '$2' is listed but not installed on this Mac." >&2
    exit 1
  fi
  printf '  %-22s %8s B\n' "$1.wav" "$size"
}

echo "Generating into $OUT"
mk de_testeingabe Anna      "Das ist eine Testeingabe."
mk de_long        Anna      "Ich schreibe diesen Satz mit der Spracherkennung auf meinem Telefon."
mk de_markus      Anna      "Guten Morgen, wie geht es Ihnen heute?"
mk en_control     Samantha  "This is a test of the English recognizer."
echo "Done."
