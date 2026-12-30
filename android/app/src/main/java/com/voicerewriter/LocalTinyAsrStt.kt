package com.voicerewriter

import android.content.Context
import android.util.Log
import com.tinyasr.TinyAsr
import com.whispercpp.whisper.WhisperCpuConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * On-device STT via tinyasr — an INT4 Zipformer RNN-T with hotword biasing that measurably
 * helps rather than hurts. See [TinyAsrModelManager] for why it is here and [TinyAsr] for the
 * mechanism.
 *
 * One structural advantage over [LocalParakeetStt]: tinyasr takes its hotwords **per
 * transcription**, not at recognizer construction. Parakeet has to rebuild its whole
 * recognizer whenever the vocabulary changes (the hotwords file is part of its config), so
 * its cache key includes the term list. Here the loaded model is independent of the bias
 * list, so a vocab edit costs nothing and the cache key is just the pack id.
 */
object LocalTinyAsrStt {

    private const val TAG = "LocalTinyAsrStt"

    private val loadLock = Mutex()

    @Volatile private var handle: TinyAsr.Handle? = null

    /** Which pack [handle] holds, so a language switch reloads instead of decoding with the wrong pack. */
    @Volatile private var handleKey: String? = null

    /**
     * Reparse the shared `"Glossary: a, b, c."` string (see
     * [textproc.VocabCorrector.biasPrompt]) into hotword phrases, rather than threading a
     * second vocab-shaped parameter through every call site for one consumer.
     *
     * Unlike [LocalParakeetStt], case is **preserved**. Parakeet's tokenizer and output are
     * lowercase so it lowercases to match; tinyasr is a cased model and expands each phrase
     * into original/lower/title-case variants itself, so the canonical spelling is exactly
     * what we want to hand it — it is the spelling we are trying to get back out.
     *
     * Note the list arrives pre-truncated: `biasPrompt` caps at ~200 characters for Whisper's
     * prompt budget, which yields far fewer than tinyasr's 32-phrase ceiling. That is a limit
     * worth lifting later, but it errs on the safe side — interference grows with list length.
     */
    private fun phrasesFromBiasPrompt(biasPrompt: String?): List<String> {
        if (biasPrompt.isNullOrBlank()) return emptyList()
        return biasPrompt.removePrefix("Glossary: ").removeSuffix(".")
            .split(", ")
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .take(TinyAsr.MAX_PHRASES)
    }

    private suspend fun acquire(context: Context, pack: TinyAsrPack): TinyAsr.Handle =
        loadLock.withLock {
            val cached = handle
            if (cached != null && cached.isOpen && handleKey == pack.modelId) return@withLock cached
            // A different pack was loaded (or the handle was closed): release before loading
            // ~38 MB of replacement, so the two never coexist in memory.
            cached?.close()
            handle = null
            handleKey = null
            val t0 = System.nanoTime()
            val fresh = withContext(Dispatchers.IO) {
                TinyAsr.load(
                    asr = pack.asrFile(context),
                    vad = TinyAsrModelManager.vadFile(context),
                    para = TinyAsrModelManager.paraFile(context).takeIf { it.isFile },
                    threads = WhisperCpuConfig.preferredThreadCount,
                )
            }
            handle = fresh
            handleKey = pack.modelId
            Log.i(TAG, "loaded ${pack.modelId} in ${(System.nanoTime() - t0) / 1_000_000}ms langs=${fresh.languages()}")
            fresh
        }

    /** Transcribe [samples] (16 kHz mono, normalized -1..1). [biasPrompt] is the shared vocab glossary. */
    suspend fun transcribe(
        context: Context,
        settings: Settings,
        samples: FloatArray,
        biasPrompt: String? = null,
        pack: TinyAsrPack = TinyAsrModelManager.ENGLISH,
    ): String {
        if (!pack.isReady(context)) {
            throw IllegalStateException("${pack.label} not downloaded. Open Settings → Voice → Download model.")
        }
        val language = DictationLanguage.normalize(settings.sttLanguage)
        if (!pack.supports(language)) {
            // Routing should have prevented this; failing loudly beats decoding Hindi with an
            // English transducer, which produces confident nonsense rather than an error.
            throw IllegalStateException("${pack.label} cannot transcribe '$language'.")
        }
        val phrases = phrasesFromBiasPrompt(biasPrompt)
        val seconds = samples.size / AudioRecorder.SAMPLE_RATE.toFloat()

        val t0 = System.nanoTime()
        val h = acquire(context, pack)
        val tLoaded = System.nanoTime()
        val text = withContext(Dispatchers.Default) {
            h.transcribe(samples = samples, language = pack.decodeLanguage(language), phrases = phrases)
        }
        val tDone = System.nanoTime()
        Log.i(
            TAG,
            "audio=${"%.1f".format(seconds)}s load=${(tLoaded - t0) / 1_000_000}ms " +
                "infer=${(tDone - tLoaded) / 1_000_000}ms threads=${WhisperCpuConfig.preferredThreadCount} " +
                "model=${pack.modelId} lang=${pack.decodeLanguage(language)} phrases=${phrases.size}",
        )
        return text.trim()
    }

    /** Preload ahead of the first dictation. Best-effort; hotwords are per-call so none are needed here. */
    suspend fun warm(context: Context, pack: TinyAsrPack = TinyAsrModelManager.ENGLISH) {
        if (!pack.isReady(context)) return
        runCatching { acquire(context, pack) }
            .onFailure { Log.w(TAG, "warm failed for ${pack.modelId}: ${it.message}") }
    }

    /** Release the loaded pack (~38 MB of native memory). Safe to call when nothing is loaded. */
    suspend fun release() = loadLock.withLock {
        handle?.close()
        handle = null
        handleKey = null
    }
}
