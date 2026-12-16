package com.voicerewriter

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The rating gate. Every clause is a veto, so each test here removes exactly one thing from a
 * qualifying set and asserts the ask is withheld — that is the only way to show a clause is
 * actually load-bearing rather than decorative.
 */
class RatePromptTest {

    /** Someone the app has plainly worked for, on Play, never asked. */
    private fun qualifying() = RatePrompt.Signals(
        fromPlay = true,
        alreadyAsked = false,
        tappedRateRow = false,
        dictations = 40,
        streakDays = 7,
        acceptRate = 95,
        lastDictationAccepted = true,
    )

    @Test
    fun `asks the person it is meant for`() {
        assertTrue(RatePrompt.shouldAsk(qualifying()))
    }

    @Test
    fun `never off Play, where the sheet cannot submit a review anyway`() {
        assertFalse(RatePrompt.shouldAsk(qualifying().copy(fromPlay = false)))
    }

    @Test
    fun `never twice`() {
        assertFalse(RatePrompt.shouldAsk(qualifying().copy(alreadyAsked = true)))
    }

    /**
     * The closest thing to knowing they have rated: they went to Settings and tapped the row.
     * Play tells us nothing, so this is the only evidence that will ever exist.
     */
    @Test
    fun `never someone who already went looking for the listing`() {
        assertFalse(RatePrompt.shouldAsk(qualifying().copy(tappedRateRow = true)))
    }

    @Test
    fun `not before the app has visibly stuck`() {
        assertFalse(RatePrompt.shouldAsk(qualifying().copy(dictations = RatePrompt.MIN_DICTATIONS - 1)))
        assertTrue(RatePrompt.shouldAsk(qualifying().copy(dictations = RatePrompt.MIN_DICTATIONS)))
    }

    /** Volume alone is not habit: one long first session should not qualify. */
    @Test
    fun `not on a single day of heavy use`() {
        assertFalse(RatePrompt.shouldAsk(qualifying().copy(dictations = 500, streakDays = 1)))
    }

    /**
     * The clause that matters most. Insertion failing is the most common complaint in the
     * tracker, and asking that person for a rating is asking for the one star.
     */
    @Test
    fun `never when it has been going badly`() {
        assertFalse(RatePrompt.shouldAsk(qualifying().copy(acceptRate = 40)))
        assertFalse(RatePrompt.shouldAsk(qualifying().copy(acceptRate = RatePrompt.MIN_ACCEPT_RATE - 1)))
        assertTrue(RatePrompt.shouldAsk(qualifying().copy(acceptRate = RatePrompt.MIN_ACCEPT_RATE)))
    }

    /**
     * A good lifetime record still ends in a failed insert sometimes, and that is the worst
     * second to ask. Play forbids a "do you like the app?" dialog in front of the sheet, so this
     * timing check is the only place that care can be taken.
     */
    @Test
    fun `never immediately after one that did not land`() {
        assertFalse(RatePrompt.shouldAsk(qualifying().copy(lastDictationAccepted = false)))
    }

    /**
     * `acceptRate` is -1 when there is no data at all. It must not sail past a `>=` on a
     * threshold it was never compared against meaningfully.
     */
    @Test
    fun `the no-data sentinel does not qualify`() {
        assertFalse(RatePrompt.shouldAsk(qualifying().copy(acceptRate = -1)))
    }

    @Test
    fun `a brand new install is never asked`() {
        val fresh = RatePrompt.Signals(
            fromPlay = true,
            alreadyAsked = false,
            tappedRateRow = false,
            dictations = 0,
            streakDays = 0,
            acceptRate = -1,
            lastDictationAccepted = false,
        )
        assertFalse(RatePrompt.shouldAsk(fresh))
    }

    /**
     * History off means [DictationHistory.record] never bumps a counter, so these stay at zero
     * forever and the person is never asked. Pinned as intended behaviour, not an accident:
     * someone who opted out of local history has not opted into being measured for a prompt.
     */
    @Test
    fun `someone with history turned off is never asked`() {
        val historyOff = qualifying().copy(dictations = 0, streakDays = 0, acceptRate = -1, lastDictationAccepted = false)
        assertFalse(RatePrompt.shouldAsk(historyOff))
    }
}
