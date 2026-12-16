package com.voicerewriter

/**
 * Decides where to cut a recording while it is still being made, so each finished piece can be
 * transcribed in the background and only the last piece is left when the user stops.
 *
 * Fed one Silero VAD probability per [frame] of audio, in order. A cut lands in the middle of a
 * pause once the pause has lasted [cutSilenceSamples] and the piece so far is at least
 * [minPieceSamples] long, so pieces end between words rather than inside them. A piece that runs
 * past [maxPieceSamples] without such a pause (someone who never stops for breath) is cut at its
 * quietest frame in the last [fallbackWindowSamples], which bounds how much is left after stop.
 *
 * The rule and its defaults were tuned off-device against whole-take transcription; see the PR.
 * Free of Android types so it runs in JVM tests.
 */
class PauseSegmenter(
    private val frame: Int = SileroVad.CHUNK,
    private val cutSilenceSamples: Int = (0.5 * SAMPLE_RATE).toInt(),
    private val minPieceSamples: Int = 4 * SAMPLE_RATE,
    private val maxPieceSamples: Int = 20 * SAMPLE_RATE,
    private val fallbackWindowSamples: Int = 3 * SAMPLE_RATE,
    private val speechProb: Float = 0.5f,
    private val silenceProb: Float = 0.35f,
) {
    companion object {
        const val SAMPLE_RATE = 16_000
    }

    /** Start of the current piece, in samples from the start of the recording. */
    var pieceStart = 0
        private set

    private var frames = 0
    private var silenceStart = -1
    private var spoke = false

    /** Probabilities of the current piece's frames, for the quietest-frame fallback. */
    private val recent = ArrayList<Float>()

    fun reset() {
        pieceStart = 0
        frames = 0
        silenceStart = -1
        spoke = false
        recent.clear()
    }

    /**
     * Feed the next frame's speech probability. Returns the sample index to cut at (everything
     * before it is a finished piece), or -1 for no cut.
     */
    fun offer(prob: Float): Int {
        val frameStart = frames * frame
        val frameEnd = frameStart + frame
        frames++
        recent.add(prob)

        if (prob >= speechProb) {
            spoke = true
            silenceStart = -1
        } else if (prob >= silenceProb) {
            // In-between (0.35..0.5): quiet speech — a soft fricative, a word trailing off. It
            // does not start a pause, and it must not be absorbed into one that is already
            // running either. Without this, a 50 ms dip, 450 ms of quiet speech and another dip
            // read as one 0.55 s "pause", and the cut lands mid-word: the cut point is the
            // midpoint of silenceStart..frameEnd, which by then is inside the speech.
            silenceStart = -1
        } else if (spoke) {
            if (silenceStart < 0) silenceStart = frameStart
            if (frameEnd - silenceStart >= cutSilenceSamples && silenceStart - pieceStart >= minPieceSamples) {
                return cutAt((silenceStart + frameEnd) / 2 / frame * frame)
            }
        }
        if (frameEnd - pieceStart >= maxPieceSamples) {
            // Quietest frame in the window, never the piece's very first frame (a zero-length piece).
            val firstOfPiece = pieceStart / frame
            val lo = maxOf(firstOfPiece + 1, frames - 1 - fallbackWindowSamples / frame)
            var best = lo // earliest of equally quiet frames
            for (f in lo + 1 until frames) {
                if (recent[f - firstOfPiece] < recent[best - firstOfPiece]) best = f
            }
            return cutAt(best * frame)
        }
        return -1
    }

    private fun cutAt(sample: Int): Int {
        // Frames of the new piece already seen (those after the cut) keep their probabilities.
        val firstOfPiece = pieceStart / frame
        val keepFrom = sample / frame - firstOfPiece
        val kept = recent.subList(keepFrom.coerceIn(0, recent.size), recent.size).toList()
        recent.clear()
        recent.addAll(kept)
        pieceStart = sample
        silenceStart = -1
        spoke = false
        return sample
    }
}
