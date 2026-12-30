# `:tinyasr` — on-device STT via tinyasr

A third local speech-to-text engine beside `:lib` (whisper.cpp) and Parakeet (sherpa-onnx).
Upstream is [dkaraush/tinyasr](https://github.com/dkaraush/tinyasr), **Apache-2.0**, pinned in
`native/Cargo.toml` at rev `c2e03f2`. Models come from
[TelegramMessenger/tinyasr](https://huggingface.co/TelegramMessenger/tinyasr) on Hugging Face,
also Apache-2.0 (trained on YODAS v3, CC BY 3.0; VAD is Silero, MIT).

## Why it is here

It is the only one of the three local engines whose contextual biasing measurably *helps*.
Measured on the Tier-1 set (22 clips, `en-ru-uk`, beam=4), with an 11-noun seed lexicon:

| | WER | entity recall |
|---|---|---|
| no biasing | 0.242 | 33% |
| hotwords @ score 4.0 | **0.219** | 39% |

Whisper's `initial_prompt` does the opposite — fed a glossary it took WER from 0.28 to 0.30.
The difference is mechanical, not a tuning accident: tinyasr compiles hotwords into an
Aho-Corasick automaton over BPE token ids with **exact partial-match refund on failure
fallback** (Icefall / sherpa-onnx `ContextGraph` semantics), so a biased phrase that does not
complete costs nothing and audio that does not contain the phrase is never taxed.

Concretely, `"github.com slash open whisper slash app"` decodes as
`"github.com slash OpenWispr slash app"` — bit-identical on an M-series Mac and a Pixel 7.

It also emits punctuation, capitalization and numerals itself, and upstream reports Hindi
FLEURS WER 10.4 against Apple's 26.1 — Hindi currently falls all the way back to Whisper here.

**It is not the default.** Upstream's English FLEURS WER (7.8) trails Apple Speech (7.4), and it
has not been benched against Parakeet on real user audio yet. It ships selectable, not selected.

## Layout

```
native/            Rust JNI shim (cdylib) -> libtinyasr_jni.so
src/main/java/     com.tinyasr.TinyAsr — the Kotlin surface
src/main/jniLibs/  generated, gitignored
build-native.sh    cargo + NDK clang cross-compile
```

The shim is **Rust, not C**, on purpose. `include/tinyasr.h` exposes only free-text context
biasing (`tinyasr_file_set_context`, which extracts its own phrases from a chat title/bio);
the explicit hotword list `Transcription::set_context_phrases` is Rust-only, and it is the
one feature that makes this engine worth shipping. Binding the C API would cost it.

There is no `externalNativeBuild` here, unlike `:lib` and `:llm` — cargo produces the `.so`
directly, so Gradle just packages it from `jniLibs`.

## Building

```sh
cd android/tinyasr && ./build-native.sh
```

Needs `rustup target add aarch64-linux-android` and an Android NDK (r27+ — Play rejects native
code that is not 16 KB ELF aligned; the script pins the same r29 `:llm` uses and verifies the
alignment rather than trusting the flag). Produces a ~1 MB stripped arm64 `.so`.

Re-run it when `native/` changes or the pinned rev moves. The `.so` is gitignored; 25 MB of
generated object code does not belong in git (see `android/mlc4j` for how that goes). CI builds
it before Gradle — see the "Build tinyasr JNI shim" step in `ci.yml` and `release.yml`.

## Testing the JNI boundary

`:app`'s unit tests cover routing, but nothing there loads the `.so`. The native path is
exercised by `tinyasr/src/androidTest/.../TinyAsrJniTest.kt`, on a real device:

```
adb shell mkdir -p /data/local/tmp/tinyasr/wav/bench /data/local/tmp/tinyasr/wav/hi
adb push en-ru-uk.tzf hi-mr-ur.tzf silero_vad.onnx tinypar.tpar /data/local/tmp/tinyasr/
adb push url-01.wav /data/local/tmp/tinyasr/wav/bench/
adb push s1.wav /data/local/tmp/tinyasr/wav/hi/
./gradlew :tinyasr:connectedDebugAndroidTest
```

Two deliberate choices:

- **It lives in `:tinyasr`, not `:app`.** `connectedAndroidTest` uninstalls the package under
  test when it finishes. Run from `:app` on a phone someone actually dictates with, that wipes
  their history and settings. This module's test APK has nothing to lose.
- **Fixtures are pushed, not bundled.** A 38 MB model inside a test APK would slow every build
  for a suite that runs on demand. Without the fixtures each test skips via `assumeTrue`, so a
  plain `connectedAndroidTest` on a clean device stays green instead of going red for a missing
  file. Check `skipped="0"` in the XML report if you need the run to mean something.

## Script-locked vs code-switching decoding

The Hindi pack reports five languages, not three: `["hi", "hi-Deva", "mr", "mr-Deva", "ur"]`.
The bare code and the `-Deva` code are different decoding modes, and the difference shows up in
the output:

| mode      | same audio                                                 |
|-----------|------------------------------------------------------------|
| `hi`      | मुझे यह **project** कल तक पूरा करना है.   (English kept in Latin) |
| `hi-Deva` | मुझे यह **प्रोजेक्ट** कल तक पूरा करना है। (everything Devanagari)  |

`TinyAsrPack.decodeLanguage` asks for the scripted mode. On real Hindi audio it scored 0.000
WER against pure-Devanagari references where `hi` scored 0.148 — all of that difference being
loanword script, not misheard words — and it emits the danda (।) rather than a full stop.

The code-switching mode is the closest thing in the tree to what
`scratch/spec-hinglish-finetune.md` is chasing. It is not wired up, on purpose: shipping it
under the label "Hindi" would surprise.

## Gotchas

- **Packs are grouped by upstream**, not by us: English ships as `en-ru-uk`, Hindi as
  `hi-mr-ur`. There is **no pack containing both English and Hindi**, and a session decodes
  exactly one language, so **code-switched Hinglish has nowhere to run**. `TinyAsrRoutingTest`
  pins this so a future pack change surfaces as a failing test.
- **Published packs are gzipped** and tinyasr cannot read them; `TinyAsrModelManager` inflates
  after download. Peak disk is roughly pack size x2, transient.
- **Hotword score has a sharp cliff.** 4.0 is just under it. At 6.0 the graph injects its
  phrases into unrelated audio — one clip decoded as
  `"1,250 Claude Claude Claude Claude Upgrad Saoirse 3:30 Push"`. Re-run the sweep before
  raising `TinyAsr.HOTWORDS_SCORE`.
- **Upstream caps a context graph at 32 phrases**; longer lists interfere more, not less. The
  same clip that decoded cleanly with 11 phrases degraded `github.com` to `gitub.com` with 27.
- Emails and phone numbers are never rescued by biasing at any score (`john@acme.com` decodes
  as `"john at Acme.com"`). That is an inverse-text-normalization gap and belongs in
  `EntityNormalizer`, not here.
