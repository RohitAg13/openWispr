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
 * Manages the on-device NVIDIA Parakeet-TDT transducer bundles for sherpa-onnx.
 *
 * Two bundles, one architecture, same four files (encoder/decoder/joiner `.int8.onnx` +
 * `tokens.txt`):
 *
 *  - [MODEL_ID] ("parakeet") — TDT-0.6b-v2, **English only**. Billed as the fastest + most
 *    accurate choice and the default on an English phone (on-device S25 p50 ~238ms / p95
 *    ~491ms, prose WER below whisper-small).
 *  - [ULTRA_MODEL_ID] ("parakeet_ultra") — Moondream's Parakeet Ultra, post-trained on
 *    TDT-0.6b-v3: identical graph shape, 25 European languages including Italian. This is what
 *    a non-English dictation runs on, instead of falling back to a Whisper model.
 *
 * Both were exported by the sherpa-onnx project from the same recipe, so the loader needs no
 * branching — only the paths and the language table differ.
 *
 * Same shape as [WhisperModelManager] (download with progress, readiness check) but the model
 * is a directory of files rather than a single ggml blob.
 */
object ParakeetModelManager {

    const val MODEL_ID = "parakeet"
    const val ULTRA_MODEL_ID = "parakeet_ultra"

    /**
     * One downloaded transducer bundle.
     *
     * @param languages dictation-language codes it can transcribe; [DictationLanguage.normalize]
     *   runs first, so junk codes read as English.
     * @param minEncoderBytes truncation floor for the big file — the downloader verifies exact
     *   length and checksum, but a file this size can predate that.
     */
    class Spec(
        val id: String,
        val label: String,
        val sizeLabel: String,
        private val repo: String,
        val encoder: String,
        val decoder: String,
        val joiner: String,
        val tokens: String,
        val minEncoderBytes: Long,
        val languages: Set<String>,
        val approxBytes: Long,
        /** sherpa-onnx's hotword path needs the v2 tokenizer's BPE vocab; see [supportsHotwords]. */
        val supportsHotwords: Boolean,
    ) {
        val files: List<String> get() = listOf(encoder, decoder, joiner, tokens)

        /** Small files first so the long encoder fetch isn't holding up a usable-looking set. */
        val fetchOrder: List<String> get() = listOf(tokens, decoder, joiner, encoder)

        fun url(name: String) = "https://huggingface.co/$repo/resolve/main/$name"

        fun supports(language: String): Boolean =
            languages.contains(DictationLanguage.normalize(language))

        fun dir(context: Context): File = File(File(context.filesDir, "models"), id).apply { mkdirs() }

        fun file(context: Context, name: String): File = File(dir(context), name)
    }

    private val V2 = Spec(
        id = MODEL_ID,
        label = "Parakeet",
        sizeLabel = "~631MB",
        repo = "csukuangfj/sherpa-onnx-nemo-parakeet-tdt-0.6b-v2-int8",
        encoder = "encoder.int8.onnx",
        decoder = "decoder.int8.onnx",
        joiner = "joiner.int8.onnx",
        tokens = "tokens.txt",
        minEncoderBytes = 400L * 1024 * 1024,
        languages = setOf("en"),
        approxBytes = 631L * 1024 * 1024,
        supportsHotwords = true,
    )

    private val ULTRA = Spec(
        id = ULTRA_MODEL_ID,
        label = "Parakeet Ultra",
        sizeLabel = "~650MB",
        repo = "csukuangfj/sherpa-onnx-nemo-parakeet-tdt-0.6b-ultra-int8",
        encoder = "encoder.int8.onnx",
        decoder = "decoder.int8.onnx",
        joiner = "joiner.int8.onnx",
        tokens = "tokens.txt",
        minEncoderBytes = 400L * 1024 * 1024,
        // 25 European languages, the set NVIDIA's v3 (and therefore Ultra) was trained on.
        languages = setOf(
            "bg", "cs", "da", "de", "el", "en", "es", "et", "fi", "fr", "hr", "hu", "it",
            "lt", "lv", "mt", "nl", "pl", "pt", "ro", "ru", "sk", "sl", "sv", "uk",
        ),
        approxBytes = 650L * 1024 * 1024,
        supportsHotwords = false, // no bpe.vocab shipped for the v3 tokenizer
    )

    val SPECS: List<Spec> = listOf(V2, ULTRA)

    fun spec(id: String): Spec? = SPECS.firstOrNull { it.id == id }

    /**
     * The bundle to install on this device for [language]: v2 when English covers it, otherwise
     * Ultra. Null when neither can hear the language (Hindi, Arabic, Chinese, …) — then a Whisper
     * size is the right download and installing 650MB of Ultra would buy nothing. Used by
     * [DeviceFit] so an Italian phone starts on a model that can actually hear Italian.
     */
    fun forLanguage(language: String): String? = when {
        V2.supports(language) -> V2.id
        ULTRA.supports(language) -> ULTRA.id
        else -> null
    }

    /** Every file name any bundle owns, so cleanup can tell our leftovers from a retired model's. */
    fun bundleFiles(): List<String> = SPECS.flatMap { it.files }.distinct()

    fun modelDir(context: Context, id: String = MODEL_ID): File =
        (spec(id) ?: V2).dir(context)

    fun file(context: Context, name: String, id: String = MODEL_ID): File =
        (spec(id) ?: V2).file(context, name)

    fun encoderPath(context: Context, id: String = MODEL_ID) = file(context, (spec(id) ?: V2).encoder, id).absolutePath
    fun decoderPath(context: Context, id: String = MODEL_ID) = file(context, (spec(id) ?: V2).decoder, id).absolutePath
    fun joinerPath(context: Context, id: String = MODEL_ID) = file(context, (spec(id) ?: V2).joiner, id).absolutePath
    fun tokensPath(context: Context, id: String = MODEL_ID) = file(context, (spec(id) ?: V2).tokens, id).absolutePath

    fun isReady(context: Context, id: String = MODEL_ID): Boolean {
        val s = spec(id) ?: return false
        val dir = s.dir(context)
        if (s.files.any { !File(dir, it).exists() }) return false
        return File(dir, s.encoder).length() > s.minEncoderBytes
    }

    /**
     * Download the four bundle files, reporting overall progress 0f..1f weighted by byte size
     * (the encoder is ~98% of the bytes). Throws on network error.
     */
    suspend fun download(context: Context, id: String = MODEL_ID, onProgress: (Float) -> Unit) =
        withContext(Dispatchers.IO) {
            val s = spec(id) ?: throw IllegalArgumentException("Unknown Parakeet model: $id")
            if (isReady(context, id)) { onProgress(1f); return@withContext }
            val dir = s.dir(context)
            // Small files first (cheap), then the encoder, which is ~98% of the bytes and the only
            // one worth reporting progress for. Each resumes independently via ModelDownloader.
            for (name in s.fetchOrder) {
                val target = File(dir, name)
                if (target.exists() && (name != s.encoder || target.length() > s.minEncoderBytes)) continue
                ModelDownloader.fetch(s.url(name), target) { p -> if (name == s.encoder) onProgress(p) }
            }
            if (!isReady(context, id)) throw IllegalStateException("${s.label} bundle looks incomplete after download.")
            onProgress(1f)
        }

    /**
     * Delete one bundle, freeing its bytes. Returns bytes reclaimed. Only the four files that
     * bundle owns ([Spec.files]) and their download sidecars are removed — the directory is
     * shared with nothing, but deleting by name rather than wiping the dir keeps it that way.
     */
    suspend fun delete(context: Context, id: String = MODEL_ID): Long = withContext(Dispatchers.IO) {
        val s = spec(id) ?: return@withContext 0L
        var freed = 0L
        for (name in s.files) freed += ModelDownloader.deleteWithSidecars(s.file(context, name))
        if (_activeId == id && _downloadState.value == "done") _downloadState.value = "idle"
        freed
    }

    // --- Lifecycle-independent download, so it survives whichever screen started it ---
    // (e.g. onboarding finishing and closing its Activity, which cancels any composition-
    // scoped coroutine). Any screen can observe [downloadState]/[downloadProgress] to show
    // live progress without owning the download itself.
    //
    // ponytail: one shared trio of flows, not one per bundle — a device downloads a single
    // speech model at a time. Per-id state only earns its keep if the UI ever runs two
    // downloads side by side.

    private val managerScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val _downloadState = MutableStateFlow("idle") // "idle" | "downloading" | "done" | "error"
    val downloadState: StateFlow<String> = _downloadState.asStateFlow()
    private val _downloadProgress = MutableStateFlow(0f)
    val downloadProgress: StateFlow<Float> = _downloadProgress.asStateFlow()
    private val _downloadError = MutableStateFlow<String?>(null)
    val downloadError: StateFlow<String?> = _downloadError.asStateFlow()

    @Volatile private var _activeId: String? = null

    /** Idempotent: no-ops if this bundle is already downloaded or a download is already in flight. */
    fun ensureDownloading(context: Context, id: String = MODEL_ID) {
        if (_downloadState.value == "downloading") return
        val appContext = context.applicationContext
        if (isReady(appContext, id)) { _downloadState.value = "done"; _activeId = id; return }
        _downloadState.value = "downloading"; _downloadProgress.value = 0f; _downloadError.value = null
        _activeId = id
        managerScope.launch {
            try {
                download(appContext, id) { p -> _downloadProgress.value = p }
                _downloadState.value = "done"
            } catch (t: Throwable) {
                Log.w("ParakeetModel", "download of $id failed", t)
                _downloadError.value = t.message ?: "Download failed"
                _downloadState.value = "error"
            }
        }
    }
}
