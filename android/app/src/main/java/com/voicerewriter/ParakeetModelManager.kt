package com.voicerewriter

import android.content.Context
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/**
 * One on-device Parakeet bundle: four sherpa-onnx files (encoder/decoder/joiner int8 onnx +
 * tokens.txt) living in their own directory under `filesDir/models/`.
 *
 * There are two of these — see [ParakeetModelManager.ENGLISH] and
 * [ParakeetModelManager.MULTILINGUAL] — because the 25-language bundle is not a free upgrade
 * over v2 for English, and English is where most dictation happens. Rather than pick a winner
 * on the user's behalf, the engine routing in [OnDeviceStt.resolveModel] sends English to v2 and
 * the other 24 languages to the multilingual bundle.
 *
 * Each instance owns its own directory and its own download state, so the two never collide and
 * a user who switches language downloads the second bundle without disturbing the first.
 */
class ParakeetBundle internal constructor(
    /** The [Settings.sttModel] value that selects this bundle. */
    val modelId: String,
    val label: String,
    val sizeLabel: String,
    /** Hugging Face repo holding the sherpa-onnx int8 export. */
    private val repo: String,
    /** Directory name under `filesDir/models/`. Must be stable: it is what's already on disk. */
    private val dirName: String,
    /**
     * Dictation languages this bundle can actually transcribe. Picking anything outside this
     * set has to route elsewhere — the point of the split.
     */
    val languages: Set<String>,
    /**
     * Whether the sherpa "hotwords" vocab-biasing path can run against this bundle. It needs a
     * BPE vocab file matching the model's own tokenizer, and the one we ship
     * (`assets/parakeet_bpe.vocab`) was generated from v2's. v3 uses a different unified
     * 8,192-token multilingual tokenizer, so that file would be silently wrong for it — wrong
     * in the worst way, producing plausible nonsense rather than an error. Off until someone
     * generates and verifies a v3 vocab. See [LocalParakeetStt].
     */
    val supportsHotwords: Boolean,
) {

    private fun hf(file: String) = "https://huggingface.co/$repo/resolve/main/$file"

    /** Directory holding the bundle, e.g. `filesDir/models/parakeet/`. */
    fun modelDir(context: Context): File =
        File(File(context.filesDir, "models"), dirName).apply { mkdirs() }

    fun file(context: Context, name: String): File = File(modelDir(context), name)

    fun encoderPath(context: Context) = file(context, ParakeetModelManager.ENCODER).absolutePath
    fun decoderPath(context: Context) = file(context, "decoder.int8.onnx").absolutePath
    fun joinerPath(context: Context) = file(context, "joiner.int8.onnx").absolutePath
    fun tokensPath(context: Context) = file(context, "tokens.txt").absolutePath

    fun supports(language: String): Boolean = DictationLanguage.normalize(language) in languages

    fun isReady(context: Context): Boolean {
        val dir = modelDir(context)
        if (ParakeetModelManager.FILES.any { !File(dir, it).exists() }) return false
        return File(dir, ParakeetModelManager.ENCODER).length() > ParakeetModelManager.MIN_ENCODER_BYTES
    }

    /**
     * Download the four bundle files, reporting overall progress 0f..1f weighted by byte size
     * (the encoder is ~98% of the bytes). Throws on network error.
     */
    suspend fun download(context: Context, onProgress: (Float) -> Unit) = withContext(Dispatchers.IO) {
        if (isReady(context)) { onProgress(1f); return@withContext }
        val dir = modelDir(context)
        // Small files first (cheap), then the encoder, which is ~98% of the bytes and the only
        // one worth reporting progress for. Each resumes independently via ModelDownloader.
        for (name in ParakeetModelManager.FILES_IN_FETCH_ORDER) {
            val target = File(dir, name)
            if (target.exists() &&
                (name != ParakeetModelManager.ENCODER ||
                    target.length() > ParakeetModelManager.MIN_ENCODER_BYTES)
            ) continue
            ModelDownloader.fetch(hf(name), target) { p ->
                if (name == ParakeetModelManager.ENCODER) onProgress(p)
            }
        }
        if (!isReady(context)) throw IllegalStateException("$label bundle looks incomplete after download.")
        onProgress(1f)
    }

    /**
     * Delete this bundle, freeing its bytes. Returns bytes reclaimed. Only the four files this
     * bundle owns and their download sidecars are removed — deleting by name rather than wiping
     * the directory keeps the other bundle safe even if they ever shared one.
     */
    suspend fun delete(context: Context): Long = withContext(Dispatchers.IO) {
        var freed = 0L
        for (name in ParakeetModelManager.FILES) freed += ModelDownloader.deleteWithSidecars(file(context, name))
        if (_downloadState.value == "done") _downloadState.value = "idle"
        freed
    }

    // --- Lifecycle-independent download, so it survives whichever screen started it ---
    // (e.g. onboarding finishing and closing its Activity, which cancels any composition-
    // scoped coroutine). Any screen can observe [downloadState]/[downloadProgress] to show
    // live progress without owning the download itself.

    private val managerScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val _downloadState = MutableStateFlow("idle") // "idle" | "downloading" | "done" | "error"
    val downloadState: StateFlow<String> = _downloadState.asStateFlow()
    private val _downloadProgress = MutableStateFlow(0f)
    val downloadProgress: StateFlow<Float> = _downloadProgress.asStateFlow()
    private val _downloadError = MutableStateFlow<String?>(null)
    val downloadError: StateFlow<String?> = _downloadError.asStateFlow()

    /** Idempotent: no-ops if already downloaded or a download is already in flight. */
    fun ensureDownloading(context: Context) {
        if (_downloadState.value == "downloading") return
        val appContext = context.applicationContext
        if (isReady(appContext)) { _downloadState.value = "done"; return }
        _downloadState.value = "downloading"; _downloadProgress.value = 0f; _downloadError.value = null
        managerScope.launch {
            try {
                download(appContext) { p -> _downloadProgress.value = p }
                _downloadState.value = "done"
            } catch (t: Throwable) {
                Log.w("ParakeetModel", "download failed for $modelId", t)
                _downloadError.value = t.message ?: "Download failed"
                _downloadState.value = "error"
            }
        }
    }
}

/**
 * The on-device NVIDIA Parakeet transducer bundles for sherpa-onnx — a faster, more accurate
 * alternative to whisper.cpp (on-device S25 STT p50 ~238ms / p95 ~491ms, prose WER below
 * whisper-small). Each bundle is four files; the int8 encoder dominates at ~622MB, so a set
 * is ~631MB.
 *
 * ## Why there are two
 *
 * v2 is English-only. v3 covers 25 European languages and detects the language from the audio
 * with no prompting, which is what finally makes on-device German, French and the rest viable
 * — until now a non-English dictation had to fall back to whisper.cpp, which is markedly worse
 * on those languages than v3 is.
 *
 * The catch, measured from NVIDIA's own published benchmarks rather than assumed: v3 is
 * slightly *worse* at English than v2. Six of eight English suites regress, most by a little
 * (LibriSpeech clean 1.69 -> 1.93 WER) but SPGI Speech nearly doubles, 2.17 -> 3.97. SPGI is
 * professional/financial prose, which is close to how a lot of people dictate here, so swapping
 * v2 out wholesale would have made the default engine worse for the English majority in order
 * to serve everyone else.
 *
 * So both exist, and [OnDeviceStt.resolveModel] routes by dictation language. An English user
 * keeps exactly the bundle and the accuracy they have today and never downloads v3; a German
 * user gets v3 instead of Whisper. Nobody carries both unless they actually switch languages.
 *
 * Note the directory names: v2 stays at `models/parakeet/`, which is where it already sits on
 * every installed device. That is deliberate — it means this change needs no migration and no
 * re-download for existing users. v3 gets its own `models/parakeet-v3/`.
 */
object ParakeetModelManager {

    const val ENCODER = "encoder.int8.onnx"

    /** Files inside a bundle dir; names match the sherpa-onnx int8 release. Same for v2 and v3. */
    internal val FILES = listOf(ENCODER, "decoder.int8.onnx", "joiner.int8.onnx", "tokens.txt")

    /** Small files first so the long encoder fetch isn't holding up a usable-looking set. */
    internal val FILES_IN_FETCH_ORDER =
        listOf("tokens.txt", "decoder.int8.onnx", "joiner.int8.onnx", ENCODER)

    // Encoder is the big one; a floor here catches a truncated file that predates the
    // downloader's exact-length and checksum verification.
    internal const val MIN_ENCODER_BYTES = 400L * 1024 * 1024

    /**
     * The 25 languages Parakeet Ultra is trained on. Ultra is a post-train of NVIDIA's
     * parakeet-tdt-0.6b-v3, so this is v3's own `language:` list from its model card rather
     * than the "25 European languages" prose — the two could drift and only the list is
     * checkable. Codes are whisper.cpp's, which [DictationLanguage] also uses, so a value here
     * can be compared directly against [Settings.sttLanguage].
     */
    val MULTILINGUAL_LANGUAGES: Set<String> = setOf(
        "en", "es", "fr", "de", "bg", "hr", "cs", "da", "nl", "et", "fi", "el", "hu",
        "it", "lv", "lt", "mt", "pl", "pt", "ro", "sk", "sl", "sv", "ru", "uk",
    )

    /** v2: English only, and the best English we can run on-device. The default. */
    val ENGLISH = ParakeetBundle(
        modelId = "parakeet",
        label = "Parakeet (fastest + most accurate)",
        sizeLabel = "~631MB",
        repo = "csukuangfj/sherpa-onnx-nemo-parakeet-tdt-0.6b-v2-int8",
        dirName = "parakeet",
        languages = setOf(DictationLanguage.DEFAULT),
        supportsHotwords = true,
    )

    /**
     * Parakeet Ultra: 25 European languages in one bundle. Moondream's post-train of NVIDIA's
     * v3, same architecture and tokenizer, better on every benchmark group they published
     * (FLEURS 11.62 -> 9.55 WER, Italian 2.61 -> 2.00). The dir and id are new rather than
     * reusing v3's, because the weights behind them are not the same model.
     */
    val MULTILINGUAL = ParakeetBundle(
        modelId = "parakeet-ultra",
        label = "Parakeet Ultra (25 European languages)",
        sizeLabel = "~650MB",
        repo = "csukuangfj/sherpa-onnx-nemo-parakeet-tdt-0.6b-ultra-int8",
        dirName = "parakeet-ultra",
        languages = MULTILINGUAL_LANGUAGES,
        supportsHotwords = false,
    )

    val ALL = listOf(ENGLISH, MULTILINGUAL)

    // --- Aliases for the default bundle, so the many call sites that only ever meant "the
    // --- recommended on-device engine" (Defaults, DeviceFit, the Settings model picker) read
    // --- the same as before.
    val MODEL_ID: String get() = ENGLISH.modelId
    val LABEL: String get() = ENGLISH.label
    val SIZE_LABEL: String get() = ENGLISH.sizeLabel

    /** The bundle a stored [Settings.sttModel] selects, or null if it isn't a Parakeet id. */
    fun forId(modelId: String): ParakeetBundle? = ALL.firstOrNull { it.modelId == modelId }

    /**
     * The best bundle for a dictation language, or null if Parakeet cannot serve it at all (in
     * which case the caller falls back to Whisper). English prefers v2 for the accuracy; every
     * other language Ultra supports gets Ultra.
     */
    fun forLanguage(language: String): ParakeetBundle? {
        val code = DictationLanguage.normalize(language)
        if (ENGLISH.supports(code)) return ENGLISH
        return if (MULTILINGUAL.supports(code)) MULTILINGUAL else null
    }

    /** The bundle filenames, so cleanup can tell our leftovers from a retired model's. */
    fun bundleFiles(): List<String> = FILES
}
