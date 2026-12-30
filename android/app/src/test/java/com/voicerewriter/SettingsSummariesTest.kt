package com.voicerewriter

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The Settings hub trades a page that showed every control for six rows that each claim to state
 * their current value. These are that claim.
 */
class SettingsSummariesTest {

    // --- the engine note under the language row ---
    // It went stale once already: it promised Whisper for Hindi after Hindi started routing to
    // tinyasr. These pin it to what the router actually returns.

    @Test fun `the engine note stays quiet when the selected model is the one that runs`() {
        assertEquals(null, engineNoteFor(ParakeetModelManager.ENGLISH.modelId, "en"))
        assertEquals(null, engineNoteFor("small", "hi"))
    }

    @Test fun `hindi on parakeet names tinyasr, which is what now runs`() {
        val note = engineNoteFor(ParakeetModelManager.ENGLISH.modelId, "hi")
        assertEquals("Uses ${TinyAsrModelManager.HINDI.label}", note)
    }

    @Test fun `a language nothing local covers still admits it falls back to whisper`() {
        // Japanese: no Parakeet bundle, no tinyasr pack.
        val note = engineNoteFor(ParakeetModelManager.ENGLISH.modelId, "ja")
        assertTrue("should name Whisper, got '$note'", note!!.startsWith("Uses Whisper"))
        assertTrue("should say which engine fell short, got '$note'", note.contains("Parakeet"))
    }

    @Test fun `a european language on parakeet names the multilingual bundle`() {
        assertEquals("Uses Parakeet multilingual", engineNoteFor(ParakeetModelManager.ENGLISH.modelId, "de"))
    }

    @Test fun `tinyasr english with a language no pack covers blames tinyasr, not parakeet`() {
        val note = engineNoteFor(TinyAsrModelManager.ENGLISH.modelId, "ja")
        assertTrue("should name Whisper, got '$note'", note!!.startsWith("Uses Whisper"))
        assertTrue("should blame tinyasr, got '$note'", note.contains("tinyasr"))
    }


    @Test
    fun `voice summary names the language first and the engine second`() {
        assertEquals("English · on-device", voiceSummary("en", "local"))
        assertEquals("English · Groq", voiceSummary("en", "groq"))
    }

    /**
     * An unrecognised provider must not render as the raw key. `sttProvider` is a stored string,
     * so a build that adds a provider — or a settings file written by a newer version — can put
     * a value here that this `when` has never seen.
     */
    @Test
    fun `an unknown engine falls back to prose, not to its key`() {
        assertEquals("English · custom endpoint", voiceSummary("en", "custom"))
        assertEquals("English · custom endpoint", voiceSummary("en", "some-future-provider"))
    }

    @Test
    fun `a bad language code degrades to English rather than showing the code`() {
        // DictationLanguage.label normalizes; the row must never read "Dictation language: zz".
        assertFalse(voiceSummary("zz", "local").contains("zz"))
    }

    @Test
    fun `cleanup summary reports both halves independently`() {
        assertEquals("Smart cleanup on · AI polish off", cleanupSummary(true, PolishLevel.OFF))
        assertEquals("Smart cleanup off · AI polish off", cleanupSummary(false, PolishLevel.OFF))
        assertEquals("Smart cleanup on · AI polish full", cleanupSummary(true, PolishLevel.FULL))
        assertEquals("Smart cleanup on · AI polish light", cleanupSummary(true, PolishLevel.LIGHT))
    }

    @Test
    fun `bubble off says only that`() {
        // Not "Off · only in text fields": a gate on something that is not running is not a fact
        // about the user's bubble, it is a fact about a setting they cannot currently see.
        assertEquals("Off", bubbleSummary(false, true, 1.4f, 0.5f))
    }

    @Test
    fun `bubble at its defaults says nothing about size or opacity`() {
        assertEquals("Only in text fields", bubbleSummary(true, true, 1f, 1f))
        assertEquals("Always visible", bubbleSummary(true, false, 1f, 1f))
    }

    @Test
    fun `bubble names size and opacity once they differ from the default`() {
        assertEquals("Only in text fields · 1.25×", bubbleSummary(true, true, 1.25f, 1f))
        assertEquals("Only in text fields · 60%", bubbleSummary(true, true, 1f, 0.6f))
        assertEquals("Always visible · 0.75× · 35%", bubbleSummary(true, false, 0.75f, 0.35f))
    }

    /**
     * The summary clamps through [BubblePrefs] rather than printing the stored float directly.
     * Without it a corrupt or out-of-range value reaches the row as "2.40×" — a size the bubble
     * will never draw, since the service clamps it on the way in.
     */
    @Test
    fun `an out-of-range stored value is summarised as what the bubble will actually do`() {
        assertEquals("Only in text fields · 1.50×", bubbleSummary(true, true, 9f, 1f))
        assertEquals("Only in text fields · 35%", bubbleSummary(true, true, 1f, -2f))
        // NaN clamps to the default, which the row then omits entirely.
        assertEquals("Only in text fields", bubbleSummary(true, true, Float.NaN, Float.NaN))
    }

    @Test
    fun `privacy summary distinguishes forever from a retention window`() {
        assertEquals("History on · audio kept 30 days", privacySummary(true, 30))
        assertEquals("History on · audio kept forever", privacySummary(true, 0))
    }

    /**
     * With history off the audio window is meaningless — turning history off purges the
     * recordings — so the row must not go on to quote one.
     */
    @Test
    fun `history off does not quote an audio retention it is not honouring`() {
        val s = privacySummary(false, 90)
        assertEquals("History off · nothing is saved", s)
        assertFalse(s.contains("90"))
    }

    @Test
    fun `every summary is short enough to sit on one row`() {
        // The row gives a subtitle roughly 46 characters before it wraps on a 390dp screen.
        val longest = listOf(
            voiceSummary("en", "custom"),
            cleanupSummary(true, PolishLevel.MEDIUM),
            bubbleSummary(true, false, 0.75f, 0.35f),
            privacySummary(true, 30),
        ).maxBy { it.length }
        assertTrue("too long for one row: $longest", longest.length <= 46)
    }
}
