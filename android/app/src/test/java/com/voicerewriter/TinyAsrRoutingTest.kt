package com.voicerewriter

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * tinyasr adds a third on-device engine, and the routing rule it brings is the awkward one:
 * its packs are grouped by upstream (`en-ru-uk`, `hi-mr-ur`), so "the user picked tinyasr"
 * does not by itself say which pack runs — and for most languages *no* pack exists.
 *
 * The failure these guard against is the same silent one [OnDeviceSttLanguageTest] describes:
 * handing a dictation to a transducer that never saw the language returns confident nonsense
 * rather than an error. So an uncovered language must fall through to the Parakeet/Whisper
 * routing instead of staying on tinyasr.
 */
class TinyAsrRoutingTest {

    private val tinyEn = TinyAsrModelManager.ENGLISH.modelId
    private val tinyHi = TinyAsrModelManager.HINDI.modelId

    @Test fun `tinyasr ids are recognised as tinyasr and nothing else`() {
        assertTrue(OnDeviceStt.isTinyAsr(tinyEn))
        assertTrue(OnDeviceStt.isTinyAsr(tinyHi))
        assertFalse(OnDeviceStt.isParakeet(tinyEn))
        assertFalse(OnDeviceStt.isTinyAsr(ParakeetModelManager.ENGLISH.modelId))
        assertFalse(OnDeviceStt.isTinyAsr("small"))
    }

    @Test fun `an explicit tinyasr choice is honoured for a language its pack covers`() {
        assertEquals(tinyEn, OnDeviceStt.resolveModel(tinyEn, "en"))
        assertEquals(tinyHi, OnDeviceStt.resolveModel(tinyHi, "hi"))
    }

    @Test fun `language picks the pack, so hindi on the english pack moves to the hindi one`() {
        // The user chose tinyasr and then chose Hindi: they should get tinyasr's Hindi pack
        // without having to know the packs are grouped by language.
        assertEquals(tinyHi, OnDeviceStt.resolveModel(tinyEn, "hi"))
        assertEquals(tinyEn, OnDeviceStt.resolveModel(tinyHi, "en"))
    }

    @Test fun `russian and urdu resolve, because upstream grouped them into our two packs`() {
        assertEquals(tinyEn, OnDeviceStt.resolveModel(tinyEn, "ru"))
        assertEquals(tinyEn, OnDeviceStt.resolveModel(tinyEn, "uk"))
        assertEquals(tinyHi, OnDeviceStt.resolveModel(tinyEn, "mr"))
        assertEquals(tinyHi, OnDeviceStt.resolveModel(tinyEn, "ur"))
    }

    @Test fun `a language no tinyasr pack covers falls through instead of decoding wrong`() {
        // Japanese, Arabic, Tamil: upstream has packs for these, but we ship only two.
        for (lang in listOf("ja", "ar", "ta", "de")) {
            val id = OnDeviceStt.resolveModel(tinyEn, lang)
            assertFalse("$lang must not stay on a tinyasr pack", OnDeviceStt.isTinyAsr(id))
            assertTrue(
                "$lang should land on Parakeet or Whisper, got $id",
                OnDeviceStt.isParakeet(id) || WhisperModelManager.MODELS.any { it.id == id },
            )
        }
    }

    @Test fun `german still reaches the multilingual parakeet bundle through tinyasr fallback`() {
        // Falling off tinyasr must not cost the user the better engine for their language:
        // German has no tinyasr pack here but does have a Parakeet one.
        assertEquals(ParakeetModelManager.MULTILINGUAL.modelId, OnDeviceStt.resolveModel(tinyEn, "de"))
    }

    @Test fun `tinyasr is not the default, so existing installs are untouched`() {
        // Upstream's own English WER (7.8 FLEURS) trails Apple's 7.4 and we have not benched
        // it against Parakeet on real audio yet. It ships selectable, not selected.
        assertFalse(OnDeviceStt.isTinyAsr(Defaults.STT_PROVIDERS.getValue("local").defaultModel))
        assertFalse(OnDeviceStt.isTinyAsr(OnDeviceStt.resolveModel("", "en")))
        assertFalse(OnDeviceStt.isTinyAsr(OnDeviceStt.resolveModel("nonsense-model-id", "en")))
    }

    @Test fun `packs are looked up by id and by language`() {
        assertEquals(TinyAsrModelManager.ENGLISH, TinyAsrModelManager.forId(tinyEn))
        assertNull(TinyAsrModelManager.forId("small"))
        assertNotNull(TinyAsrModelManager.forLanguage("hi"))
        assertNull("no pack should claim a language it was not trained on", TinyAsrModelManager.forLanguage("ja"))
    }

    @Test fun `no pack claims both english and hindi, so hinglish has nowhere to run`() {
        // Not a limitation of our routing: upstream ships no en+hi pack and decodes exactly one
        // language per session. Pinned so a future pack change surfaces here as a failing test
        // rather than as a quietly wrong assumption elsewhere.
        for (pack in TinyAsrModelManager.ALL) {
            assertFalse(
                "${pack.modelId} unexpectedly covers both en and hi",
                pack.supports("en") && pack.supports("hi"),
            )
        }
    }

    @Test fun `each pack spells out every language it covers for the settings row`() {
        // The row is labelled after one language but the pack carries three, so the meta line
        // is the only place a Marathi or Ukrainian speaker can discover their language is here.
        assertEquals("English, Russian, Ukrainian", TinyAsrModelManager.ENGLISH.languageLabel)
        assertEquals("Hindi, Marathi, Urdu", TinyAsrModelManager.HINDI.languageLabel)
        for (pack in TinyAsrModelManager.ALL) {
            assertEquals(
                "${pack.modelId} lost a language between its code set and its label",
                pack.languages.size,
                pack.languageLabel.split(", ").size,
            )
        }
    }
}
