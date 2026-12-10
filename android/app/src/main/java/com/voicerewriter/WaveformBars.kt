package com.voicerewriter

import kotlin.math.exp
import kotlin.math.max

/**
 * The bubble's waveform as numbers: what each bar is heading for, and how tall it is right now.
 *
 * Levels arrive from the recorder every ~55ms, but the bubble redraws every frame while it is
 * listening — 60 to 120 times a second. Snapping the bars to each new level made them move in
 * visible steps at ~18 per second, which reads as lag even though the level itself is current.
 * So a level only sets a bar's *target*; [step] moves the drawn height toward it on every frame,
 * and the bars glide between readings instead of jumping.
 *
 * The easing is exponential and driven by elapsed time, not by frame count, so a 120Hz screen
 * and a 60Hz screen show the same motion, and a dropped frame catches up instead of slowing the
 * bars down.
 *
 * Kept free of Android types so the motion can be unit-tested on the JVM.
 */
class WaveformBars(
    private val count: Int = REST.size,
    /** Shortest a bar may be, as a fraction of its full height. See [BubbleView.pushAmplitude]. */
    private val floor: Float = 0.20f,
) {

    companion object {
        /** The resting waveform from the design, so the pill never opens on a flat line. */
        internal val REST = floatArrayOf(0.40f, 0.73f, 1.00f, 0.67f, 0.87f, 0.47f)

        /**
         * How quickly a bar closes on its target: after this long it has covered ~63% of the gap.
         * A little under the ~55ms between readings, so each bar is mostly where the last level
         * put it by the time the next one lands — smooth, without trailing behind the voice.
         */
        const val TIME_CONSTANT_MS = 45f
    }

    private val target = FloatArray(count)
    private val shown = FloatArray(count)

    init {
        reset()
    }

    /** Back to the resting shape, drawn and targeted, with nothing left in flight. */
    fun reset() {
        for (i in 0 until count) {
            target[i] = REST[i % REST.size]
            shown[i] = target[i]
        }
    }

    /** A fresh level (0..1): shifts the targets left, newest on the right. */
    fun push(level: Float) {
        for (i in 0 until count - 1) target[i] = target[i + 1]
        target[count - 1] = max(floor, level.coerceIn(0f, 1f))
    }

    /** Move every drawn height toward its target by [elapsedMs] worth of easing. */
    fun step(elapsedMs: Long) {
        if (elapsedMs <= 0) return
        val k = 1f - exp(-elapsedMs / TIME_CONSTANT_MS)
        for (i in 0 until count) shown[i] += (target[i] - shown[i]) * k
    }

    /** Drawn height of bar [i] (0 is the oldest, leftmost), as a fraction of full height. */
    operator fun get(i: Int): Float = shown[i]

    val size: Int get() = count
}
