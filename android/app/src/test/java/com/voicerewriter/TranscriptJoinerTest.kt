package com.voicerewriter

import org.junit.Assert.assertEquals
import org.junit.Test

class TranscriptJoinerTest {
    @Test fun joinsPiecesWithOneSpace() =
        assertEquals("Hello there. How are you?", TranscriptJoiner.join(listOf(" Hello there. ", "How are you? ")))

    @Test fun skipsPiecesThatHeardNothing() =
        assertEquals("one two", TranscriptJoiner.join(listOf("one", "", "  ", "two")))

    @Test fun onePieceIsUnchanged() =
        assertEquals("Just this.", TranscriptJoiner.join(listOf("Just this.")))

    @Test fun nothingHeardIsEmpty() =
        assertEquals("", TranscriptJoiner.join(listOf("", " ")))
}
