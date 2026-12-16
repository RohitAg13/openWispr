package com.voicerewriter

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Covers the restore side of the bubble-position fix. The read/write of SharedPreferences needs a
 * device, but the placement decision is where the bugs live, so that part is a pure function.
 */
class BubblePrefsTest {

    private val screenW = 1080
    private val screenH = 2400
    private val size = 168

    private fun resolve(x: Int, y: Int) =
        BubblePrefs.resolvePosition(x, y, 48, 600, screenW, screenH, size)

    @Test
    fun `an unset position falls back to the default corner`() {
        assertEquals(48 to 600, resolve(BubblePrefs.UNSET, BubblePrefs.UNSET))
    }

    @Test
    fun `a half-written position still falls back rather than mixing a default with a saved axis`() {
        assertEquals(48 to 600, resolve(300, BubblePrefs.UNSET))
        assertEquals(48 to 600, resolve(BubblePrefs.UNSET, 300))
    }

    @Test
    fun `a position that fits is returned untouched`() {
        assertEquals(300 to 900, resolve(300, 900))
    }

    @Test
    fun `zero is a real position, not treated as unset`() {
        assertEquals(0 to 0, resolve(0, 0))
    }

    @Test
    fun `a position saved on a wider screen is pulled back into view`() {
        // Dragged to the right edge in landscape (2400 wide), then restored in portrait.
        assertEquals((screenW - size) to 900, resolve(2400 - size, 900))
    }

    @Test
    fun `a negative position is pulled back on screen`() {
        // FLAG_LAYOUT_NO_LIMITS lets a drag push the bubble past the edge.
        assertEquals(0 to 0, resolve(-200, -50))
    }

    @Test
    fun `the bubble is never placed with its body below the bottom edge`() {
        val (_, y) = resolve(100, screenH + 500)
        assertEquals(screenH - size, y)
    }

    @Test
    fun `a bubble larger than the screen is pinned to the origin instead of throwing`() {
        // coerceIn(0, negative) would throw; the degenerate case has to collapse to 0.
        assertEquals(0 to 0, BubblePrefs.resolvePosition(500, 500, 48, 600, 100, 100, 400))
    }

    // ---- Appearance clamps ----
    //
    // The read path clamps as well as the write path, so these cover a stored value going out of
    // range by any route: an older build's default, a hand-edited prefs file, or a slider range
    // that a later version narrows.

    @Test
    fun `an unset bubble size and opacity read as the design default`() {
        assertEquals(1f, BubblePrefs.clampScale(1f), 0f)
        assertEquals(1f, BubblePrefs.clampOpacity(1f), 0f)
    }

    @Test
    fun `a bubble smaller than the minimum touch target is clamped up`() {
        assertEquals(BubblePrefs.MIN_SCALE, BubblePrefs.clampScale(0.1f), 0f)
        assertEquals(BubblePrefs.MIN_SCALE, BubblePrefs.clampScale(0f), 0f)
        assertEquals(BubblePrefs.MIN_SCALE, BubblePrefs.clampScale(-3f), 0f)
    }

    @Test
    fun `a bubble bigger than a thumb is clamped down`() {
        assertEquals(BubblePrefs.MAX_SCALE, BubblePrefs.clampScale(12f), 0f)
    }

    @Test
    fun `opacity can never reach invisible, which would make the bubble an unfindable tap trap`() {
        assertEquals(BubblePrefs.MIN_OPACITY, BubblePrefs.clampOpacity(0f), 0f)
        assertEquals(BubblePrefs.MIN_OPACITY, BubblePrefs.clampOpacity(-1f), 0f)
        assertTrue(BubblePrefs.MIN_OPACITY > 0f)
    }

    @Test
    fun `opacity above fully opaque is clamped, so a layer alpha can never exceed 255`() {
        assertEquals(1f, BubblePrefs.clampOpacity(1.4f), 0f)
        assertEquals(1f, BubblePrefs.clampOpacity(Float.MAX_VALUE), 0f)
    }

    @Test
    fun `values inside the range are returned untouched`() {
        assertEquals(0.8f, BubblePrefs.clampScale(0.8f), 0f)
        assertEquals(1.25f, BubblePrefs.clampScale(1.25f), 0f)
        assertEquals(0.5f, BubblePrefs.clampOpacity(0.5f), 0f)
    }

    /**
     * `coerceIn` propagates NaN rather than clamping it, which would reach `saveLayerAlpha` as a
     * NaN alpha and a NaN window width. A stored float can be NaN if the file is corrupt.
     */
    @Test
    fun `NaN falls back to the default instead of propagating into geometry`() {
        assertEquals(1f, BubblePrefs.clampScale(Float.NaN), 0f)
        assertEquals(1f, BubblePrefs.clampOpacity(Float.NaN), 0f)
    }
}
