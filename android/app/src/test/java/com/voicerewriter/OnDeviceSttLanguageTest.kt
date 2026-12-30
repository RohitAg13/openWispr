package com.voicerewriter

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Which on-device engine a dictation actually runs on is decided by the dictation *language*,
 * not by the stored model id, and there are three possible answers:
 *
 *  - English -> the v2 Parakeet bundle, which is English-only and the best English we have
 *  - one of v3's other 24 European languages -> the multilingual Parakeet bundle
 *  - anything else (Hindi, Arabic, Japanese, ...) -> whisper.cpp
 *
 * Every failure this guards against is silent. Pick Hindi and keep a European-language
 * transducer and you get its best guess at Devanagari speech with no error anywhere; pick
 * German and get routed to Whisper and you get a worse transcription than the device could
 * manage. The routing lives in one pure function so every call site agrees; these pin it.
 */
class OnDeviceSttLanguageTest {

    private val parakeet = ParakeetModelManager.ENGLISH.modelId
    private val multilingual = ParakeetModelManager.MULTILINGUAL.modelId

    @Test fun `english keeps parakeet, which is the recommended default`() {
        assertEquals(parakeet, OnDeviceStt.resolveModel(parakeet, "en"))
    }

    @Test fun `hindi routes off parakeet, because no parakeet bundle has hindi`() {
        val id = OnDeviceStt.resolveModel(parakeet, "hi")
        assertTrue("must not stay on a European-language engine", !OnDeviceStt.isParakeet(id))
        // It used to land on Whisper. tinyasr is the default for Hindi now — the one engine
        // here that was actually trained on it rather than merely able to emit it.
        assertEquals(TinyAsrModelManager.HINDI.modelId, id)
    }

    @Test fun `marathi and urdu follow hindi onto the same pack`() {
        for (lang in TinyAsrModelManager.DEFAULT_LANGUAGES) {
            assertEquals(
                "$lang should default to tinyasr",
                TinyAsrModelManager.HINDI.modelId,
                OnDeviceStt.resolveModel(parakeet, lang),
            )
        }
    }

    @Test fun `languages tinyasr merely supports keep the engine they already had`() {
        // en/ru/uk are inside a tinyasr pack but are NOT defaults: Parakeet already serves them
        // and nothing measured here says tinyasr is better. Pinned so widening
        // DEFAULT_LANGUAGES stays a deliberate, reviewed edit rather than a side effect of
        // adding a pack.
        for (lang in listOf("en", "ru", "uk")) {
            val id = OnDeviceStt.resolveModel(parakeet, lang)
            assertTrue("$lang should still be a Parakeet bundle, got $id", OnDeviceStt.isParakeet(id))
        }
    }

    @Test fun `a whisper model is left alone in any language`() {
        for (lang in listOf("en", "hi", "ta", "de")) {
            assertEquals("small", OnDeviceStt.resolveModel("small", lang))
        }
    }

    @Test fun `an unknown model id still falls back to the local default`() {
        assertEquals(
            Defaults.STT_PROVIDERS.getValue("local").defaultModel,
            OnDeviceStt.resolveModel("no-such-model", "en"),
        )
    }

    @Test fun `an unknown model plus an unsupported language lands on whisper, not the default`() {
        // The default is Parakeet, so the fallback and the language rule must compose in the
        // right order — resolve the id first, then apply the language constraint.
        val id = OnDeviceStt.resolveModel("no-such-model", "hi")
        assertTrue(!OnDeviceStt.isParakeet(id))
    }

    @Test fun `an unrecognized language code is treated as english and keeps parakeet`() {
        // normalize() coerces junk to "en"; routing must agree rather than stranding the user
        // on Whisper because of a bad preference write.
        assertEquals(parakeet, OnDeviceStt.resolveModel(parakeet, "klingon"))
    }

    // ---- the multilingual bundle ----

    @Test fun `german routes to the multilingual bundle rather than whisper`() {
        // This is the bug Julian reported: German dictation was being decoded by an
        // English-only model, and the only escape was a fallback to Whisper.
        assertEquals(multilingual, OnDeviceStt.resolveModel(parakeet, "de"))
    }

    @Test fun `every language v3 claims resolves to a parakeet bundle`() {
        for (code in ParakeetModelManager.V3_LANGUAGES) {
            val id = OnDeviceStt.resolveModel(parakeet, code)
            assertTrue("$code should stay on Parakeet, got $id", OnDeviceStt.isParakeet(id))
        }
    }

    @Test fun `english prefers v2 over v3, because v3 is worse at english`() {
        // Not a style preference: six of eight of NVIDIA's English suites regress on v3, and
        // SPGI Speech nearly doubles (2.17 -> 3.97 WER). If this ever flips, the whole reason
        // for keeping two bundles has gone.
        assertEquals(parakeet, OnDeviceStt.resolveModel(parakeet, "en"))
        assertNotEquals(multilingual, OnDeviceStt.resolveModel(multilingual, "en"))
    }

    @Test fun `every v3 language is one the user can actually select`() {
        // DictationLanguage.normalize() silently coerces an unknown code to English, so a
        // language in V3_LANGUAGES but missing from DictationLanguage.ALL would be unreachable
        // — the routing would claim to support it while the picker could never produce it.
        val selectable = DictationLanguage.ALL.map { it.code }.toSet()
        val unreachable = ParakeetModelManager.V3_LANGUAGES - selectable
        assertTrue("not offered in the language picker: $unreachable", unreachable.isEmpty())
    }

    @Test fun `the two bundles cannot overwrite each other on disk`() {
        // They share all four filenames, so only the directory keeps them apart. v2's must stay
        // "parakeet": that is where it already sits on every installed device, and changing it
        // would silently re-download 631MB for every existing user.
        assertNotEquals(
            ParakeetModelManager.ENGLISH.modelId,
            ParakeetModelManager.MULTILINGUAL.modelId,
        )
        assertEquals("parakeet", ParakeetModelManager.ENGLISH.modelId)
    }

    @Test fun `vocab biasing is confined to the bundle whose tokenizer we ship`() {
        // assets/parakeet_bpe.vocab was generated from v2's SentencePiece tokenizer. v3 uses a
        // different unified 8,192-token one, so biasing a v3 decode with that file would not
        // fail — it would quietly mis-tokenize.
        assertTrue(ParakeetModelManager.ENGLISH.supportsHotwords)
        assertTrue(!ParakeetModelManager.MULTILINGUAL.supportsHotwords)
    }

    @Test fun `forLanguage returns null only where no bundle can help`() {
        assertEquals(ParakeetModelManager.ENGLISH, ParakeetModelManager.forLanguage("en"))
        assertEquals(ParakeetModelManager.MULTILINGUAL, ParakeetModelManager.forLanguage("de"))
        assertNull(ParakeetModelManager.forLanguage("hi"))
        assertNull(ParakeetModelManager.forLanguage("ar"))
    }
}
