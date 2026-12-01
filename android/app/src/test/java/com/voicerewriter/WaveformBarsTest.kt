package com.voicerewriter

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The bubble's waveform motion. Drawing needs a device, but whether the bars glide, settle and
 * keep their order is all in [WaveformBars], which is plain arithmetic.
 */
class WaveformBarsTest {

    private val eps = 1e-4f

    /** Long enough for every bar to sit on its target, at any reasonable time constant. */
    private fun WaveformBars.settle() = step(10_000)

    private fun WaveformBars.heights() = FloatArray(size) { this[it] }

    @Test
    fun `a fresh waveform starts on the resting shape, not a flat line`() {
        val bars = WaveformBars()
        WaveformBars.REST.forEachIndexed { i, h -> assertEquals(h, bars[i], eps) }
    }

    @Test
    fun `a new level lands on the right and the older ones move left`() {
        val bars = WaveformBars(count = 3, floor = 0f)
        bars.push(0.3f)
        bars.push(0.6f)
        bars.push(0.9f)
        bars.settle()
        assertEquals(0.3f, bars[0], eps)
        assertEquals(0.6f, bars[1], eps)
        assertEquals(0.9f, bars[2], eps)
    }

    @Test
    fun `a level does not jump the bar, it eases toward it`() {
        // The whole point: one frame after a reading, the bar is on its way, not already there.
        val bars = WaveformBars(count = 1, floor = 0f)
        bars.push(0f)
        bars.settle()
        bars.push(1f)
        bars.step(16)
        assertTrue("moved", bars[0] > 0.05f)
        assertTrue("but has not arrived", bars[0] < 0.95f)
    }

    @Test
    fun `nothing moves until time passes`() {
        val bars = WaveformBars(count = 1, floor = 0f)
        bars.push(0f)
        bars.settle()
        bars.push(1f)
        bars.step(0)
        assertEquals(0f, bars[0], eps)
        bars.step(-5) // a clock that steps backwards must not throw the bar past its target
        assertEquals(0f, bars[0], eps)
    }

    @Test
    fun `the motion is the same at 120Hz as at 60Hz`() {
        // Frame-count easing would make a 120Hz phone's bars twice as fast as a 60Hz phone's.
        val at60 = WaveformBars(count = 1, floor = 0f).apply { push(0f); settle(); push(1f) }
        val at120 = WaveformBars(count = 1, floor = 0f).apply { push(0f); settle(); push(1f) }
        repeat(6) { at60.step(16) }
        repeat(12) { at120.step(8) }
        assertEquals(at60[0], at120[0], eps)
    }

    @Test
    fun `a dropped frame catches up instead of slowing the bars down`() {
        val smooth = WaveformBars(count = 1, floor = 0f).apply { push(0f); settle(); push(1f) }
        val janky = WaveformBars(count = 1, floor = 0f).apply { push(0f); settle(); push(1f) }
        repeat(4) { smooth.step(16) }
        janky.step(64)
        assertEquals(smooth[0], janky[0], eps)
    }

    @Test
    fun `a bar gets most of the way there before the next reading arrives`() {
        // Readings come every ~55ms. Trailing far behind them would read as lag of its own.
        val bars = WaveformBars(count = 1, floor = 0f)
        bars.push(0f)
        bars.settle()
        bars.push(1f)
        bars.step(55)
        assertTrue("at ${bars[0]}", bars[0] > 0.6f)
    }

    @Test
    fun `silence never draws below the floor`() {
        // Below the floor a bar draws as a dot, and six dots look like the processing state.
        val bars = WaveformBars(count = 6, floor = 0.2f)
        repeat(6) { bars.push(0f) }
        bars.settle()
        bars.heights().forEach { assertEquals(0.2f, it, eps) }
    }

    @Test
    fun `an out-of-range level is clamped to full height`() {
        val bars = WaveformBars(count = 1, floor = 0.2f)
        bars.push(7f)
        bars.settle()
        assertEquals(1f, bars[0], eps)
    }

    @Test
    fun `reset puts the resting shape back with nothing still easing`() {
        val bars = WaveformBars()
        repeat(6) { bars.push(1f) }
        bars.step(30) // mid-glide
        bars.reset()
        WaveformBars.REST.forEachIndexed { i, h -> assertEquals(h, bars[i], eps) }
        bars.settle() // and it stays there: the old targets were thrown away too
        WaveformBars.REST.forEachIndexed { i, h -> assertEquals(h, bars[i], eps) }
    }
}
