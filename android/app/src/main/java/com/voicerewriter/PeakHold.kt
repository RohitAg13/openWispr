package com.voicerewriter

import java.util.concurrent.atomic.AtomicInteger

/**
 * The loudest peak since the meter last looked, handed from the recording thread to the UI.
 *
 * The recorder produces a peak for every 512-sample read (32ms at 16kHz), but the meters poll
 * every ~55ms. Keeping only the most recent peak meant each poll saw one read and silently
 * dropped the one before it — about two reads in five never reached the waveform, so a short
 * loud syllable could land in the gap and the bars would not move at all. Holding the maximum
 * until it is taken shows every read.
 *
 * One writer ([offer], the recording thread) and one reader ([take], the meter's poll). If the
 * poll lands before a new read has finished, [take] repeats the last value instead of reporting
 * silence, so timing jitter between the two loops cannot flick a bar down to the floor.
 */
class PeakHold {

    private companion object {
        /** Nothing offered since the last [take]. Below any real peak, so `max` replaces it. */
        const val EMPTY = -1
    }

    private val held = AtomicInteger(EMPTY)

    /** Only touched by the reader. */
    private var lastTaken = 0

    /** Record a read's peak (0..32767). Called from the recording thread. */
    fun offer(peak: Int) {
        held.accumulateAndGet(peak) { a, b -> maxOf(a, b) }
    }

    /** The loudest peak since the previous call, or that call's value if nothing new arrived. */
    fun take(): Int {
        val v = held.getAndSet(EMPTY)
        if (v != EMPTY) lastTaken = v
        return lastTaken
    }

    /** Forget everything, for the start of a new take. */
    fun clear() {
        held.set(EMPTY)
        lastTaken = 0
    }
}
