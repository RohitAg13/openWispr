package com.tinyasr

import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Exercises the JNI boundary on real hardware: `System.loadLibrary`, all four native entry
 * points, and the hotword path that is the entire reason this engine ships.
 *
 * This lives in `:tinyasr` and not in `:app` deliberately. `connectedAndroidTest` uninstalls
 * the package under test when it finishes; run from `:app` that would wipe a real user's
 * dictation history and settings. The library module's own test APK has nothing to lose.
 *
 * Fixtures are not bundled — a 38 MB model in an APK would slow every build for a test that
 * only runs on demand. Push them first:
 *
 * ```
 * adb push <pack>.tzf silero_vad.onnx tinypar.tpar /data/local/tmp/tinyasr/
 * adb push bench/url-01.wav /data/local/tmp/tinyasr/wav/bench/
 * ```
 *
 * Without them every test here skips via `assumeTrue` rather than failing, so a plain
 * `connectedAndroidTest` on a clean device stays green.
 */
@RunWith(AndroidJUnit4::class)
class TinyAsrJniTest {

    private val dir = File("/data/local/tmp/tinyasr")
    private val asr = File(dir, "en-ru-uk.tzf")
    private val hindiAsr = File(dir, "hi-mr-ur.tzf")
    private val vad = File(dir, "silero_vad.onnx")
    private val para = File(dir, "tinypar.tpar")

    private fun open(): TinyAsr.Handle {
        assumeTrue("fixtures not pushed to ${dir.absolutePath}", asr.isFile && vad.isFile)
        return TinyAsr.load(asr, vad, para.takeIf { it.isFile })
    }

    /**
     * Minimal RIFF/WAVE reader: walks the chunk list rather than assuming a 44-byte header,
     * because a file written by ffmpeg carries a LIST chunk that a fixed offset would read
     * as audio. Accepts only 16 kHz mono PCM16, which is what tinyasr requires anyway.
     */
    private fun readWav(file: File): FloatArray {
        val b = ByteBuffer.wrap(file.readBytes()).order(ByteOrder.LITTLE_ENDIAN)
        require(b.int == 0x46464952) { "not RIFF: ${file.name}" } // "RIFF"
        b.int // riff size
        require(b.int == 0x45564157) { "not WAVE: ${file.name}" } // "WAVE"
        var channels = 0
        var rate = 0
        var bits = 0
        while (b.remaining() >= 8) {
            val id = b.int
            val size = b.int
            when (id) {
                0x20746d66 -> { // "fmt "
                    val end = b.position() + size
                    b.short // format tag
                    channels = b.short.toInt()
                    rate = b.int
                    b.int // byte rate
                    b.short // block align
                    bits = b.short.toInt()
                    b.position(end)
                }
                0x61746164 -> { // "data"
                    require(channels == 1 && rate == TinyAsr.SAMPLE_RATE && bits == 16) {
                        "${file.name} is ${channels}ch/${rate}Hz/${bits}bit, need 1/16000/16"
                    }
                    val out = FloatArray(size / 2)
                    for (i in out.indices) out[i] = b.short / 32768f
                    return out
                }
                else -> b.position(b.position() + size + (size and 1))
            }
        }
        throw IllegalArgumentException("no data chunk in ${file.name}")
    }

    private fun bench(name: String) = File(dir, "wav/bench/$name.wav")

    private fun openHindi(): TinyAsr.Handle {
        assumeTrue("hindi fixtures not pushed", hindiAsr.isFile && vad.isFile)
        return TinyAsr.load(hindiAsr, vad, para.takeIf { it.isFile })
    }

    @Test
    fun loads_and_reports_the_packs_languages() {
        open().use { h ->
            assertTrue(h.isOpen)
            assertEquals(listOf("en", "ru", "uk"), h.languages())
        }
    }

    @Test
    fun closing_twice_is_safe_and_further_calls_refuse() {
        val h = open()
        h.close()
        h.close()
        assertTrue(!h.isOpen)
        try {
            h.languages()
            throw AssertionError("a closed handle should not answer")
        } catch (expected: IllegalStateException) {
            // The pointer is nulled before nativeFree, so a late call cannot reach freed memory.
        }
    }

    @Test
    fun empty_audio_never_reaches_the_native_side() {
        open().use { h -> assertEquals("", h.transcribe(FloatArray(0), "en")) }
    }

    /**
     * The measurement that justifies the engine, reproduced through JNI rather than through
     * the standalone CLI driver: unbiased, `url-01` decodes "open whisper"; with the product
     * name biased, it decodes "OpenWispr". Asserting the brand rather than the whole string
     * keeps this from breaking on an unrelated punctuation change upstream.
     */
    @Test
    fun hotwords_rescue_the_product_name() {
        val wav = bench("url-01")
        assumeTrue("missing ${wav.absolutePath}", wav.isFile)
        val pcm = readWav(wav)
        open().use { h ->
            val plain = h.transcribe(pcm, "en")
            val biased = h.transcribe(pcm, "en", listOf("OpenWispr", "WisprFlow", "Parakeet"))
            assertTrue("expected speech, got '$plain'", plain.isNotBlank())
            assertTrue("unbiased output should miss the name: '$plain'", !plain.contains("OpenWispr"))
            assertTrue("biased output should carry the name: '$biased'", biased.contains("OpenWispr"))
        }
    }

    /** A phrase list over the cap is truncated by us, not silently mangled by the library. */
    @Test
    fun an_oversized_phrase_list_still_transcribes() {
        val wav = bench("url-01")
        assumeTrue("missing ${wav.absolutePath}", wav.isFile)
        val pcm = readWav(wav)
        val many = (1..TinyAsr.MAX_PHRASES * 3).map { "Phrase$it" }
        open().use { h -> assertTrue(h.transcribe(pcm, "en", many).isNotBlank()) }
    }

    /**
     * The Hindi pack exposes five codes, not three: `hi` and `hi-Deva` are separate decoding
     * modes. Pinned because the app picks `-Deva` deliberately
     * (`TinyAsrPack.decodeLanguage`), and if upstream ever stopped shipping the scripted mode
     * that choice would become a load failure on a language we made the *default* for.
     */
    @Test
    fun the_hindi_pack_still_offers_script_locked_modes() {
        openHindi().use { h ->
            val langs = h.languages()
            assertEquals(listOf("hi", "hi-Deva", "mr", "mr-Deva", "ur"), langs)
        }
    }

    /**
     * Devanagari survives the JNI string boundary. A UTF-8/UTF-16 mistake in the shim would
     * not show up on English at all, so English passing proves nothing here.
     */
    @Test
    fun devanagari_round_trips_through_jni() {
        val wav = File(dir, "wav/hi/s1.wav")
        assumeTrue("missing ${wav.absolutePath}", wav.isFile && hindiAsr.isFile)
        val pcm = readWav(wav)
        openHindi().use { h ->
            val text = h.transcribe(pcm, "hi-Deva")
            assertTrue("expected speech, got '$text'", text.isNotBlank())
            assertTrue(
                "expected Devanagari, got '$text'",
                text.any { it.code in 0x0900..0x097F },
            )
            // The danda, not a full stop: evidence the scripted mode is really what ran.
            assertTrue("expected Hindi sentence punctuation in '$text'", text.contains('\u0964'))
        }
    }

    /** A language the pack does not hold is an error from the library, not a wrong decode. */
    @Test
    fun an_unsupported_language_throws_rather_than_guessing() {
        open().use { h ->
            try {
                h.transcribe(FloatArray(TinyAsr.SAMPLE_RATE), "hi")
                throw AssertionError("hi is not in en-ru-uk and should not decode")
            } catch (expected: IllegalStateException) {
                // guard() in the JNI shim turns the Rust error into this.
            }
        }
    }
}
