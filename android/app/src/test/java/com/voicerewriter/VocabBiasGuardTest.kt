package com.voicerewriter

import com.voicerewriter.textproc.VocabCorrector
import com.voicerewriter.textproc.VocabEntry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Reproduces a real corruption from 2026-12-30 and pins the guards that stop it.
 *
 * A 31-second dictation containing the word "ASR" was stored as "tiny AI sour transcription"
 * and "a sour English", and "...is now active on your pixel" became "this your pixel". The
 * speech model was not at fault: re-running the same audio with no biasing transcribes "ASR"
 * correctly. The damage came from the user's own vocabulary, in two places at once —
 * "sour", "AI", "mean", "start", "have", "we" and "by" had been fed to the recognizer as
 * hotwords, and a learned entry mapped the alias "on" to the canonical "this".
 */
class VocabBiasGuardTest {

    private fun entry(canonical: String, vararg aliases: String, learned: Boolean = false) =
        VocabEntry(
            canonical,
            aliases.toList(),
            source = if (learned) "learned" else "manual",
            learnedAliases = if (learned) aliases.toList() else emptyList(),
        )

    // ---- what may be fed to the recognizer ----

    @Test fun `ordinary words are never biased, however they got into the vocabulary`() {
        for (w in listOf("sour", "mean", "start", "have", "we", "by", "home", "honey", "yes", "back")) {
            assertFalse("'$w' must not reach the recognizer as a hotword", VocabCorrector.worthBiasing(w))
        }
    }

    @Test fun `a hotword with no letters has nothing to match and is dropped`() {
        // "2-3" was in a real glossary and was injected over a spoken "TinyASR".
        for (w in listOf("2-3", "100", "1,250", "--")) {
            assertFalse("'$w' has no pronunciation to bias toward", VocabCorrector.worthBiasing(w))
        }
    }

    @Test fun `an ordinary lowercase phrase is not a glossary term`() {
        // "my email" was in a real glossary; the space used to be enough to pass the filter.
        for (w in listOf("my email", "the thing", "office mein")) {
            assertFalse("'$w' should not be biased", VocabCorrector.worthBiasing(w))
        }
    }

    @Test fun `names, acronyms and product terms still are`() {
        for (w in listOf("OpenWispr", "TinyASR", "Srushti", "Dishant", "E2E", "Claude", "Brahmin's")) {
            assertTrue("'$w' is exactly what a glossary is for", VocabCorrector.worthBiasing(w))
        }
    }

    @Test fun `the real glossary that broke a dictation no longer reaches the decoder`() {
        // The 28 phrases the app actually sent, in the order biasPrompt ranked them.
        val vocab = listOf(
            entry("Srushti", "Srishti"), entry("E2E", "end to end"), entry("Mani", "money", learned = true),
            entry("mean", "Mani", learned = true), entry("start", "studying", learned = true),
            entry("sour", "salad", learned = true), entry("AI", "EI", learned = true),
            entry("this", "on", learned = true), entry("have", "we", learned = true),
            entry("we", "reminder", learned = true), entry("by", "back", learned = true),
            entry("honey", "home", learned = true), entry("Claude", "cloud"),
        )
        val phrases = VocabCorrector.biasPrompt(vocab)
            .removePrefix("Glossary: ").removeSuffix(".").split(", ").filter { it.isNotBlank() }
        for (junk in listOf("sour", "AI", "this", "have", "we", "by", "honey", "mean", "start")) {
            assertFalse("biasing '$junk' is what produced \"AI sour\": $phrases", junk in phrases)
        }
        assertTrue("real terms must survive: $phrases", "Srushti" in phrases)
        assertTrue("real terms must survive: $phrases", "Claude" in phrases)
    }

    // ---- what may rewrite the transcript afterwards ----

    @Test fun `a learned entry cannot rewrite an everyday word`() {
        // "on" -> "this" is the entry that produced "this your pixel".
        val vocab = listOf(entry("this", "on", learned = true))
        val out = VocabCorrector.correct("tinyasr English is now active on your pixel", vocab)
        assertEquals("tinyasr English is now active on your pixel", out)
    }

    @Test fun `the function words a vocabulary must never touch are all covered`() {
        for (w in listOf("on", "in", "at", "to", "of", "by", "up", "we", "us", "it", "is", "be", "as", "so")) {
            assertTrue("'$w' is common enough that rewriting it is never right", VocabCorrector.isEverydayWord(w))
        }
    }

    @Test fun `a genuine name correction still applies`() {
        val vocab = listOf(entry("Srushti", "Srishti"))
        assertEquals("ask Srushti about it", VocabCorrector.correct("ask Srishti about it", vocab))
    }
}
