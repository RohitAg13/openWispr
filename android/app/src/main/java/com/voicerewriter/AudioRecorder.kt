package com.voicerewriter

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Handler
import android.os.Looper
import java.io.File
import java.io.FileOutputStream
import kotlin.math.abs
import kotlin.math.sqrt
import kotlin.math.max
import kotlin.math.min

/**
 * Captures raw 16 kHz mono PCM16 from the mic with AudioRecord. [stop] hands back the
 * take as plain samples; persisting it is [PendingAudio]'s job, and every backend is fed
 * from that durable copy rather than from a buffer that only exists in this process.
 *
 * Requires the RECORD_AUDIO permission (the activity checks before start()).
 */
class AudioRecorder(private val context: Context) {

    companion object {
        const val SAMPLE_RATE = 16_000 // Whisper is trained at 16 kHz

        /**
         * Peak sample value treated as "full" by the level meters.
         *
         * Measured, not guessed: a real 5.3s dictation recorded through this class peaks at 3592
         * of a possible 32767, with ordinary speech between 1300 and 2900 and the gaps between
         * words around 150. [MediaRecorder.AudioSource.VOICE_RECOGNITION] records quiet by
         * design — it is tuned for a recognizer, not for playback — so scaling against full
         * scale, or against the 14000 both meters used to use, pins every bar to its floor and
         * the waveform never visibly moves.
         */
        private const val FULL_SCALE_PEAK = 6000f

        /**
         * Map a raw peak from [amplitude] onto 0..1 for a level meter.
         *
         * Square root, because loudness is perceived roughly logarithmically: a linear meter
         * spends most of its travel on the loudest tenth of the range and leaves normal speech
         * crawling along the bottom. Shared by the bubble's waveform and the sheet's orb so the
         * two cannot drift apart — they are showing the same signal and should agree.
         */
        fun level(peak: Int): Float =
            sqrt((peak / FULL_SCALE_PEAK).coerceIn(0f, 1f))
        private const val SPEECH_START_PROB = 0.5f
        private const val SPEECH_END_PROB = 0.35f

        /**
         * Silence needed before auto-stop fires. Was 0.8s, which is shorter than an ordinary
         * mid-sentence pause ("so... the thing is") and cut people off mid-thought - the main
         * reason auto-stop felt broken on a phone. Tap is now the long-form gesture, so this
         * leans patient; hold-to-talk covers the case where you want to end it instantly.
         */
        private const val HANGOVER_SAMPLES = (1.6 * SAMPLE_RATE).toInt()

        /**
         * Speech that must accumulate before auto-stop can arm at all. Without this, one
         * 32ms frame over the start threshold - a cough, a door, a keyboard click - counted
         * as "they started talking", and the hangover then ended the recording before the
         * user had said a word.
         */
        private const val MIN_SPEECH_SAMPLES = (0.4 * SAMPLE_RATE).toInt()

        private const val PRE_PAD_SAMPLES = (0.2 * SAMPLE_RATE).toInt()
        private const val POST_PAD_SAMPLES = (0.3 * SAMPLE_RATE).toInt()
    }

    private var record: AudioRecord? = null
    private var worker: Thread? = null
    @Volatile private var recording = false
    private val peaks = PeakHold() // loudest read since the meters last polled; see [PeakHold]
    private val chunks = ArrayList<ShortArray>()
    private val mainHandler = Handler(Looper.getMainLooper())

    // VAD state (only used when a Silero model is available + enabled)
    private var vad: SileroVad? = null
    private var totalSamples = 0
    private var speechStarted = false
    private var firstSpeechSample = 0
    private var lastSpeechSample = 0
    private var autoStopFired = false
    private var speechSamples = 0

    val isRecording: Boolean get() = recording

    /**
     * Whether this take will actually auto-stop. False when the setting is off *and* when the
     * Silero model failed to load, which is silent otherwise - the UI used to promise "I'll
     * stop when you pause" either way and then never stop.
     */
    @Volatile var vadActive: Boolean = false
        private set

    /**
     * Loudest peak amplitude (0..32767) since the previous call, for the level meters. Taking
     * it starts a new window, so this has one caller: the meter poll.
     */
    fun amplitude(): Int = peaks.take()

    /**
     * Set before [start] to have the take cut at pauses while it is recorded ([PauseSegmenter]):
     * each finished piece is handed here, on the recording thread, so it can be transcribed
     * while the user is still talking. Keep it quick (queue the work). Null: no cutting, and
     * the take is only available whole from [stop], as before.
     */
    var onPiece: ((ShortArray) -> Unit)? = null

    /**
     * After [stop]: the audio after the last cut, or null if nothing was cut (then the whole
     * take is the only piece and the caller transcribes [stop]'s result as usual).
     */
    // Volatile, like `recording` and `vadActive` above: all three are written on the recording
    // thread and read on the caller's. The bounded `worker?.join(500)` in [stop] is the only
    // happens-before edge between them, and on timeout there isn't one.
    @Volatile
    var tail: ShortArray? = null
        private set

    @Volatile private var segmenter: PauseSegmenter? = null
    @Volatile private var lastCut = 0

    /**
     * Start capturing. If [vadAutoStop] and the Silero model loads, [onAutoStop] is
     * invoked (on the main thread) once the speaker has paused, and silence is
     * trimmed from the result.
     */
    @SuppressLint("MissingPermission")
    fun start(vadAutoStop: Boolean = false, onAutoStop: (() -> Unit)? = null) {
        if (recording) return
        chunks.clear()
        peaks.clear()
        totalSamples = 0
        speechStarted = false
        firstSpeechSample = 0
        lastSpeechSample = 0
        autoStopFired = false
        speechSamples = 0
        tail = null
        lastCut = 0
        segmenter = if (onPiece != null) PauseSegmenter() else null
        // Cutting needs the VAD even without auto-stop. vadActive stays about auto-stop only:
        // it is what tells the user "I'll stop when you pause".
        vad = if (vadAutoStop || segmenter != null) SileroVad.shared(context)?.also { it.reset() } else null
        if (vad == null) segmenter = null
        vadActive = vadAutoStop && vad != null
        val autoStop = vadActive

        val frame = SileroVad.CHUNK // 512 samples; small reads → responsive VAD
        val minBuf = max(
            AudioRecord.getMinBufferSize(SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT),
            frame * 8,
        )
        val rec = AudioRecord(
            MediaRecorder.AudioSource.VOICE_RECOGNITION,
            SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
            minBuf,
        )
        if (rec.state != AudioRecord.STATE_INITIALIZED) {
            rec.release()
            throw IllegalStateException("Couldn't initialize the microphone.")
        }
        record = rec
        recording = true
        rec.startRecording()
        worker = Thread {
            val buf = ShortArray(frame)
            val vadInst = vad
            while (recording) {
                val n = rec.read(buf, 0, frame)
                if (n <= 0) continue
                var peak = 0
                for (i in 0 until n) {
                    val a = abs(buf[i].toInt())
                    if (a > peak) peak = a
                }
                peaks.offer(peak)
                synchronized(chunks) { chunks.add(buf.copyOf(n)) }
                totalSamples += n
                if (n != frame) segmenter = null // cut points assume whole frames; finish this take whole
                if (vadInst != null && n == frame) {
                    val f = FloatArray(frame) { buf[it] / 32768f }
                    val prob = try { vadInst.process(f) } catch (_: Exception) { 0f }
                    if (autoStop) updateVad(prob, totalSamples, onAutoStop)
                    segmenter?.offer(prob)?.takeIf { it > 0 }?.let { cut -> handOver(cut) }
                }
            }
        }.also { it.start() }
    }

    /** Copy the samples from the previous cut up to [cut] and hand them to [onPiece]. */
    private fun handOver(cut: Int) {
        val piece = copyRange(lastCut, cut) ?: return
        lastCut = cut
        try { onPiece?.invoke(piece) } catch (e: Exception) {
            android.util.Log.w("AudioRecorder", "onPiece failed; finishing this take whole", e)
            segmenter = null
        }
    }

    /** Samples [from, to) of the take so far. Every chunk is one whole frame while cutting. */
    private fun copyRange(from: Int, to: Int): ShortArray? {
        if (to <= from) return null
        val frame = SileroVad.CHUNK
        val out = ShortArray(to - from)
        synchronized(chunks) {
            if (to / frame > chunks.size) return null
            var off = 0
            for (k in from / frame until to / frame) {
                chunks[k].copyInto(out, off)
                off += frame
            }
        }
        return out
    }

    /** Speech-end detection: fire [onAutoStop] once the speaker pauses. */
    private fun updateVad(prob: Float, endSample: Int, onAutoStop: (() -> Unit)?) {
        if (prob >= SPEECH_START_PROB) {
            if (!speechStarted) {
                speechStarted = true
                firstSpeechSample = max(0, endSample - SileroVad.CHUNK - PRE_PAD_SAMPLES)
            }
            lastSpeechSample = endSample
            speechSamples += SileroVad.CHUNK
        }
        // speechSamples, not speechStarted: a single stray frame over the threshold must not be
        // enough to arm the auto-stop. Trimming still keys off speechStarted, so a short blip
        // that never arms this can't lose the audio around it either.
        if (speechSamples >= MIN_SPEECH_SAMPLES && !autoStopFired && prob < SPEECH_END_PROB) {
            if (endSample - lastSpeechSample >= HANGOVER_SAMPLES) {
                autoStopFired = true
                onAutoStop?.let { cb -> mainHandler.post { cb() } }
            }
        }
    }

    /** Stop and return all captured samples (null if nothing usable was recorded). */
    fun stop(): ShortArray? {
        if (!recording && record == null) return null
        recording = false
        // Stand the segmenter down before the join, not after: the join is bounded, so on
        // timeout the recording thread is still live and would otherwise be free to make one
        // more cut while this method is draining chunks. `wasCutting` keeps what that flag was
        // for, since the tail below still needs to know whether cutting ran this take.
        val wasCutting = segmenter != null
        segmenter = null
        try { worker?.join(500) } catch (_: InterruptedException) {}
        worker = null
        record?.let { r ->
            try { r.stop() } catch (_: Exception) {}
            r.release()
        }
        record = null
        // Drain and clear under one lock. Until pieces were added, the recording thread only
        // ever *wrote* to chunks, so a racing clear was harmless; copyRange is the first reader,
        // and a clear interleaving between its size check and its indexing would throw on the
        // recording thread, which nothing catches.
        val all = synchronized(chunks) { chunks.toList().also { chunks.clear() } }
        val total = all.sumOf { it.size }
        if (total < SAMPLE_RATE / 4) return null // < ~0.25s: nothing meaningful
        val full = ShortArray(total)
        var off = 0
        for (c in all) { c.copyInto(full, off); off += c.size }
        // Pieces were handed over while recording: what is left is everything after the last
        // cut. Untrimmed on purpose — Parakeet handles silence, and a trim here could clip the
        // last word. If cutting was abandoned mid-take, the caller gets null and goes whole.
        if (lastCut > 0 && wasCutting) tail = full.copyOfRange(minOf(lastCut, total), total)
        // VAD trim: keep just the speech region (with a little padding) — avoids
        // whisper hallucinating on trailing silence.
        if (speechStarted) {
            val start = firstSpeechSample.coerceIn(0, total)
            val end = min(total, lastSpeechSample + POST_PAD_SAMPLES)
            if (end - start >= SAMPLE_RATE / 4) return full.copyOfRange(start, end)
        }
        return full
    }

    fun cancel() {
        stop()
    }
}
