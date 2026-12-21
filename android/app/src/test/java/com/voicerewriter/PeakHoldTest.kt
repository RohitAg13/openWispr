package com.voicerewriter

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * The hand-off between the recording thread and the meters. The recorder itself needs a
 * microphone, but which peak a poll sees is all in [PeakHold].
 */
class PeakHoldTest {

    @Test
    fun `before anything is recorded the meter reads silence`() {
        assertEquals(0, PeakHold().take())
    }

    @Test
    fun `a poll sees the loudest read since the last poll, not just the latest`() {
        // The bug: a loud read followed by a quiet one, and the poll only saw the quiet one.
        val hold = PeakHold()
        hold.offer(3000)
        hold.offer(400)
        assertEquals(3000, hold.take())
    }

    @Test
    fun `taking a peak starts a fresh window`() {
        val hold = PeakHold()
        hold.offer(3000)
        hold.take()
        hold.offer(500)
        assertEquals(500, hold.take())
    }

    @Test
    fun `a poll that beats the next read repeats the last value instead of dropping to silence`() {
        val hold = PeakHold()
        hold.offer(2000)
        assertEquals(2000, hold.take())
        assertEquals(2000, hold.take())
    }

    @Test
    fun `real silence still reads as silence`() {
        // Repeating the last value is only for "nothing new yet", never for a quiet read.
        val hold = PeakHold()
        hold.offer(2000)
        hold.take()
        hold.offer(0)
        assertEquals(0, hold.take())
    }

    @Test
    fun `clear forgets the previous take`() {
        val hold = PeakHold()
        hold.offer(2000)
        hold.take()
        hold.offer(1500)
        hold.clear()
        assertEquals(0, hold.take())
    }

    @Test
    fun `no peak is lost while the recorder is writing from another thread`() {
        val hold = PeakHold()
        val writer = Thread { for (p in 0..20_000) hold.offer(p % 5000) }
        var seen = 0
        writer.start()
        while (writer.isAlive) seen = maxOf(seen, hold.take())
        writer.join()
        seen = maxOf(seen, hold.take())
        assertEquals(4999, seen)
    }
}
