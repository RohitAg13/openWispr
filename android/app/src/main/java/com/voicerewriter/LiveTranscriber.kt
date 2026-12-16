package com.voicerewriter

import android.content.Context
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.Future

/**
 * Transcribes a take piece by piece while it is being recorded, so that when the user stops
 * only the last piece is left to decode. [AudioRecorder.onPiece] feeds [submit] at each pause
 * ([PauseSegmenter]); [finish] adds the tail and joins the pieces' text.
 *
 * One background thread, so pieces decode in order and never compete with each other for the
 * cores. Only used with a Parakeet bundle: a transducer decodes a short piece as well as a long
 * one, while Whisper hallucinates on short or silent clips.
 *
 * Any failure is the caller's cue to transcribe the whole take instead — the full recording is
 * always kept, so this can only ever save time, never lose words.
 */
class LiveTranscriber(
    private val context: Context,
    private val settings: Settings,
    private val biasPrompt: suspend () -> String?,
) {
    companion object {
        private const val TAG = "LiveTranscriber"

        /** Whether these settings decode on a Parakeet bundle, the only engine this is used with. */
        fun applies(context: Context, settings: Settings): Boolean =
            settings.sttProvider == "local" &&
                OnDeviceStt.isParakeet(OnDeviceStt.resolveModel(context, settings.sttModel, settings.sttLanguage))
    }

    private val worker: ExecutorService = Executors.newSingleThreadExecutor { r -> Thread(r, "live-stt") }
    private val pieces = ArrayList<Future<String>>()
    private var bias: String? = null
    private var biasLoaded = false

    /** Queue a finished piece (16 kHz mono PCM). Called on the recording thread; returns at once. */
    fun submit(samples: ShortArray) {
        val f = worker.submit<String> {
            runBlocking {
                if (!biasLoaded) { bias = biasPrompt(); biasLoaded = true }
                val t0 = System.nanoTime()
                OnDeviceStt.transcribe(context, settings, WavIo.toFloats(samples), bias).also {
                    Log.i(TAG, "piece ${samples.size / 16_000f}s in ${(System.nanoTime() - t0) / 1_000_000}ms")
                }
            }
        }
        synchronized(pieces) { pieces.add(f) }
    }

    /** Decode [tail] after any queued pieces and return the whole take's text. Throws on failure. */
    suspend fun finish(tail: ShortArray): String = withContext(Dispatchers.IO) {
        try {
            submit(tail)
            val all = synchronized(pieces) { pieces.toList() }
            TranscriptJoiner.join(all.map { it.get() })
        } finally {
            worker.shutdown()
        }
    }

    /** Abandon the take: drop queued pieces. Safe to call more than once, or after [finish]. */
    fun cancel() {
        worker.shutdownNow()
    }
}
