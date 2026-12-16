package com.voicerewriter

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PauseSegmenterTest {

    private val frame = 512
    private val sr = 16_000
    private fun frames(seconds: Double) = (seconds * sr / frame).toInt()

    /** Feed [seconds] of frames at probability [p]; return the cuts made. */
    private fun PauseSegmenter.feed(seconds: Double, p: Float): List<Int> =
        (0 until frames(seconds)).mapNotNull { offer(p).takeIf { it >= 0 } }

    @Test fun continuousSpeechUnderTheCapIsNeverCut() {
        val s = PauseSegmenter()
        assertEquals(emptyList<Int>(), s.feed(15.0, 0.9f))
    }

    @Test fun cutsInTheMiddleOfAPauseOnceItIsLongEnough() {
        val s = PauseSegmenter()
        assertEquals(emptyList<Int>(), s.feed(5.0, 0.9f))
        val speechEnd = frames(5.0) * frame
        val cuts = s.feed(1.0, 0.05f)
        assertEquals(1, cuts.size)
        // The pause has lasted 0.5s when the cut is made; the cut sits halfway into it.
        val cut = cuts[0]
        assertTrue("cut $cut should be inside the pause", cut > speechEnd && cut < speechEnd + sr / 2)
        assertEquals(0, cut % frame)
        assertEquals(cut, s.pieceStart)
    }

    @Test fun aShortPauseBetweenWordsIsNotACut() {
        val s = PauseSegmenter()
        s.feed(5.0, 0.9f)
        assertEquals(emptyList<Int>(), s.feed(0.4, 0.05f))
        assertEquals(emptyList<Int>(), s.feed(2.0, 0.9f))
    }

    @Test fun aPauseBeforeThePieceIsLongEnoughWaitsForTheNextOne() {
        val s = PauseSegmenter()
        s.feed(2.0, 0.9f)
        assertEquals("piece too short to cut", emptyList<Int>(), s.feed(1.0, 0.05f))
        s.feed(3.0, 0.9f)
        assertEquals(1, s.feed(1.0, 0.05f).size)
    }

    @Test fun silenceBeforeAnySpeechIsNotCut() {
        val s = PauseSegmenter()
        assertEquals(emptyList<Int>(), s.feed(6.0, 0.01f))
    }

    @Test fun inBetweenProbabilitiesNeitherStartNorEndAPause() {
        val s = PauseSegmenter()
        s.feed(5.0, 0.9f)
        // 0.4 is under "speech" (0.5) but over "silence" (0.35): not a pause.
        assertEquals(emptyList<Int>(), s.feed(2.0, 0.4f))
    }

    /**
     * The in-between band must also *end* a pause that is already running, not just decline to
     * start one. A 50 ms dip, 450 ms of quiet speech and a second dip otherwise read as one
     * 0.55 s pause, and the cut — the midpoint of the run — lands inside the quiet speech,
     * splitting a word across two pieces.
     */
    @Test fun inBetweenProbabilitiesEndAPauseAlreadyRunning() {
        val s = PauseSegmenter()
        s.feed(5.0, 0.9f)
        val cuts = s.feed(0.05, 0.2f) + s.feed(0.45, 0.45f) + s.feed(0.05, 0.2f)
        assertEquals("quiet speech is not a pause; nothing here may be cut", emptyList<Int>(), cuts)
    }

    /** ...and once real silence follows, the pause is timed from there, not from the first dip. */
    @Test fun aPauseIsTimedFromTheSilenceThatFollowsQuietSpeech() {
        val s = PauseSegmenter()
        s.feed(5.0, 0.9f)
        s.feed(0.05, 0.2f)
        s.feed(0.45, 0.45f)
        val quietSpeechEnd = frames(5.5) * frame
        val cuts = s.feed(1.0, 0.02f)
        assertEquals(1, cuts.size)
        assertTrue(
            "cut ${cuts[0]} must sit in the real silence, after the quiet speech at $quietSpeechEnd",
            cuts[0] >= quietSpeechEnd,
        )
    }

    @Test fun speechWithoutPausesIsCutAtItsQuietestFrameBeforeTheCap() {
        val s = PauseSegmenter()
        val cuts = ArrayList<Int>()
        var i = 0
        // 25s of speech; one slightly quieter frame at 18s, inside the last 3s before the cap.
        val quiet = frames(18.0)
        while (i < frames(25.0)) {
            s.offer(if (i == quiet) 0.6f else 0.95f).takeIf { it >= 0 }?.let { cuts.add(it) }
            i++
        }
        assertEquals(quiet * frame, cuts.first())
        assertTrue(cuts.first() <= 20 * sr)
    }

    @Test fun piecesFollowOnFromTheLastCut() {
        val s = PauseSegmenter()
        s.feed(5.0, 0.9f)
        val first = s.feed(1.0, 0.05f).single()
        s.feed(5.0, 0.9f)
        val second = s.feed(1.0, 0.05f).single()
        assertTrue(second > first)
        assertTrue("second piece ≥ 4s", second - first >= 4 * sr)
    }

    @Test fun resetStartsOver() {
        val s = PauseSegmenter()
        s.feed(5.0, 0.9f)
        s.feed(1.0, 0.05f)
        s.reset()
        assertEquals(0, s.pieceStart)
        assertEquals(emptyList<Int>(), s.feed(2.0, 0.9f))
    }
}
