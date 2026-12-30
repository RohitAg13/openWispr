package com.voicerewriter

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The Voice screen's model list. It used to show every engine at once — eight rows, five of
 * them jargon, including a Hindi-only pack and a Hinglish fine-tune offered to English
 * speakers. These pin the two rules that replaced that: show what can serve the chosen
 * language, and never hide something already on disk.
 */
class SttModelPickerTest {

    private val nothingDownloaded: (String) -> Boolean = { false }

    private fun ids(language: String, downloaded: (String) -> Boolean = nothingDownloaded) =
        sttModelOptions(ParakeetModelManager.ENGLISH.modelId, language, downloaded).map { it.id }

    @Test fun `an english speaker is not offered hindi-only models`() {
        val shown = ids("en")
        assertFalse("the Hindi pack cannot serve English", TinyAsrModelManager.HINDI.modelId in shown)
        assertFalse("the Hinglish fine-tune cannot serve English", WhisperModelManager.HINGLISH_MODEL in shown)
        assertTrue(ParakeetModelManager.ENGLISH.modelId in shown)
        assertTrue(TinyAsrModelManager.ENGLISH.modelId in shown)
    }

    @Test fun `a hindi speaker is not offered english-only or european-only models`() {
        val shown = ids("hi")
        assertFalse("Parakeet v2 is English-only", ParakeetModelManager.ENGLISH.modelId in shown)
        assertFalse("Parakeet v3 has no Hindi", ParakeetModelManager.MULTILINGUAL.modelId in shown)
        assertFalse("the en/ru/uk pack has no Hindi", TinyAsrModelManager.ENGLISH.modelId in shown)
        assertTrue(TinyAsrModelManager.HINDI.modelId in shown)
        assertTrue("Hinglish is for exactly this speaker", WhisperModelManager.HINGLISH_MODEL in shown)
    }

    @Test fun `whisper is offered in every language, because it covers all of them`() {
        for (lang in listOf("en", "hi", "de", "ja", "ta")) {
            val shown = ids(lang)
            for (m in WhisperModelManager.GENERIC) {
                assertTrue("$lang should still offer ${m.id}", m.id in shown)
            }
        }
    }

    @Test fun `a downloaded model stays listed even where it cannot run`() {
        // Not cosmetic: this table drives the delete flow. Hiding a 631MB bundle the user has
        // on disk leaves bytes they can see in Android's storage screen and cannot reclaim.
        val shown = ids("hi") { it == ParakeetModelManager.MULTILINGUAL.modelId }
        assertTrue(
            "a downloaded bundle must remain deletable",
            ParakeetModelManager.MULTILINGUAL.modelId in shown,
        )
    }

    @Test fun `every language shows something that can actually serve it`() {
        for (lang in DictationLanguage.ALL.map { it.code }) {
            assertTrue("$lang has no model at all", ids(lang).isNotEmpty())
        }
    }

    @Test fun `the delete dialog gets a bare size, not the whole subtitle`() {
        // "This frees ${size} on this device" — the Hinglish row used to carry its description
        // inside sizeLabel, which made that sentence read "frees 57MB · for mixed Hindi-English
        // speech on this device."
        val options = sttModelOptions(ParakeetModelManager.ENGLISH.modelId, "hi") { true }
        for (o in options) {
            assertFalse("${o.id} size '${o.size}' should not contain a description", "·" in o.size)
            assertTrue("${o.id} size '${o.size}' should look like a size", o.size.contains("MB"))
        }
    }

    @Test fun `only one row claims to be the most accurate`() {
        // Three rows used to: Parakeet said "fastest + most accurate", Whisper tiny said
        // "fastest", Whisper small said "most accurate".
        val metas = sttModelOptions(ParakeetModelManager.ENGLISH.modelId, "en") { true }.map { it.meta }
        assertEquals(
            "exactly one row may claim 'most accurate': $metas",
            1,
            metas.count { it.contains("most accurate") },
        )
        assertEquals("no row should claim to be 'fastest': $metas", 0, metas.count { it.contains("fastest") })
    }
}
