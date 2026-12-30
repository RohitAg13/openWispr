package com.tinyasr

import java.io.File

/**
 * On-device speech recognition via tinyasr (Apache-2.0), an INT4 Zipformer RNN-T.
 *
 * Why this engine exists alongside whisper.cpp and Parakeet: it is the only one of the
 * three whose contextual biasing measurably *helps*. Whisper's `initial_prompt` costs
 * accuracy when fed a glossary (measured: WER 0.28 -> 0.30), because a prompt prefix is
 * all-or-nothing. tinyasr compiles hotwords into an Aho-Corasick automaton over BPE token
 * ids with **exact partial-match refund on failure fallback** (Icefall / sherpa-onnx
 * ContextGraph semantics), so a biased phrase that does not complete costs nothing and
 * non-matching speech is not penalised.
 *
 * It also emits punctuation, capitalization and numerals itself, so its output needs less
 * from the cleanup model than whisper's does.
 *
 * Threading: [load] is expensive (reads a ~38 MB model) and the handle is not thread-safe
 * for concurrent transcription, so callers must serialize — [LocalTinyAsrStt] holds a
 * mutex. All methods block; call them off the main thread.
 */
object TinyAsr {

    /** tinyasr requires 16 kHz mono; [transcribe] does not resample. */
    const val SAMPLE_RATE = 16_000

    /**
     * Default beam width for the full-context pass. 1 is greedy and fastest; upstream's
     * published accuracy figures all use 4.
     */
    const val DEFAULT_BEAM = 4

    /**
     * Hotword boost, in log-probability per BPE token.
     *
     * Measured on the Tier-1 set (22 clips, en-ru-uk, beam=4) with an 11-noun seed
     * lexicon: 1.3 (upstream's default) left output unchanged, 4.0 lifted entity recall
     * and *lowered* WER 0.242 -> 0.219. Above roughly 5 the graph starts injecting its
     * phrases into unrelated audio — at 6.0 one clip decoded as
     * "1,250 Claude Claude Claude Claude Upgrad Saoirse 3:30 Push". 4.0 sits just under
     * that cliff; do not raise it without re-running the sweep.
     */
    const val HOTWORDS_SCORE = 4.0f

    /**
     * Upstream caps a context graph at 32 phrases (`MAX_PHRASES` in context.rs) and reads
     * at most 64 before discarding the rest. Callers must rank and truncate rather than
     * passing a whole vocabulary, so the phrases that survive are the ones we chose.
     * Interference also grows with list length: the same clip that decoded cleanly with
     * 11 phrases degraded "github.com" to "gitub.com" with 27.
     */
    const val MAX_PHRASES = 32

    @Volatile
    private var loaded = false

    private fun ensureLib() {
        if (loaded) return
        synchronized(this) {
            if (!loaded) {
                System.loadLibrary("tinyasr_jni")
                loaded = true
            }
        }
    }

    /**
     * A loaded model set. Read-only once created, so one instance can serve many
     * transcriptions; [close] must be called exactly once.
     */
    class Handle internal constructor(@Volatile private var ptr: Long) : AutoCloseable {

        val isOpen: Boolean get() = ptr != 0L

        /** The language codes this pack can decode, e.g. `[en, ru, uk]`. */
        fun languages(): List<String> {
            val p = ptr
            check(p != 0L) { "tinyasr handle is closed" }
            return nativeLangs(p)?.toList().orEmpty()
        }

        /**
         * Transcribe [samples] (16 kHz mono, normalized -1..1).
         *
         * [language] must be one of [languages] — tinyasr decodes exactly one language per
         * session, so there is no auto-detect and no code-switching here.
         *
         * [phrases] are hotwords to bias toward; the list is truncated to [MAX_PHRASES].
         * Phrases shorter than two BPE tokens are dropped by the library, so common
         * single-token words cannot be biased by design.
         */
        @JvmOverloads
        fun transcribe(
            samples: FloatArray,
            language: String,
            phrases: List<String> = emptyList(),
            score: Float = HOTWORDS_SCORE,
            beam: Int = DEFAULT_BEAM,
        ): String {
            val p = ptr
            check(p != 0L) { "tinyasr handle is closed" }
            if (samples.isEmpty()) return ""
            val hot = phrases.asSequence()
                .map { it.trim() }
                .filter { it.isNotEmpty() }
                .distinct()
                .take(MAX_PHRASES)
                .toList()
                .toTypedArray()
            return nativeTranscribe(p, samples, language, beam, hot, score).orEmpty()
        }

        override fun close() {
            val p = synchronized(this) { ptr.also { ptr = 0L } }
            if (p != 0L) nativeFree(p)
        }
    }

    /**
     * Load a model pack. [asr] is an uncompressed `.tzf` (the published packs are gzipped
     * and must be inflated first); [vad] is `silero_vad.onnx`; [para] is the optional
     * ~700 KB `tinypar` paragraph splitter, which only affects text over ~300 characters.
     *
     * Throws [IllegalStateException] if a file is missing or does not parse.
     */
    fun load(asr: File, vad: File, para: File? = null, threads: Int = 0): Handle {
        ensureLib()
        require(asr.isFile) { "tinyasr model missing: ${asr.absolutePath}" }
        require(vad.isFile) { "silero vad missing: ${vad.absolutePath}" }
        require(para == null || para.isFile) { "tinypar missing: ${para?.absolutePath}" }
        val h = nativeLoad(asr.absolutePath, vad.absolutePath, para?.absolutePath, threads)
        check(h != 0L) { "tinyasr failed to load ${asr.name}" }
        return Handle(h)
    }

    @JvmStatic private external fun nativeLoad(asr: String, vad: String, para: String?, threads: Int): Long
    @JvmStatic private external fun nativeFree(handle: Long)
    @JvmStatic private external fun nativeLangs(handle: Long): Array<String>?
    @JvmStatic private external fun nativeTranscribe(
        handle: Long,
        pcm: FloatArray,
        language: String,
        beam: Int,
        phrases: Array<String>,
        score: Float,
    ): String?
}
