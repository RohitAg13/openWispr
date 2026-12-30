package com.voicerewriter

import android.content.Context
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.util.zip.GZIPInputStream

/**
 * One tinyasr language pack: an INT4 Zipformer RNN-T covering a fixed set of languages.
 *
 * Packs are multi-language and the grouping is upstream's, not ours — English ships as
 * `en-ru-uk`, Hindi as `hi-mr-ur`. There is deliberately **no pack containing both English
 * and Hindi**, and [TinyAsr.Handle.transcribe] decodes exactly one language per session, so
 * code-switched Hinglish has no pack to run on. That is a property of the upstream release,
 * not something routing can work around.
 *
 * Each pack owns its directory and downloads independently, so switching language does not
 * disturb a pack already on disk.
 */
class TinyAsrPack internal constructor(
    /** The [Settings.sttModel] value that selects this pack. */
    val modelId: String,
    val label: String,
    val sizeLabel: String,
    /** File name in the Hugging Face repo's `models/`, e.g. `en-ru-uk.tzf.gz`. */
    private val packFile: String,
    /** Directory name under `filesDir/models/`. Must stay stable: it is what is on disk. */
    private val dirName: String,
    /** Dictation languages this pack can transcribe. Anything else must route elsewhere. */
    val languages: Set<String>,
    /** Rough uncompressed size, used only to sanity-check a finished download. */
    private val minInflatedBytes: Long,
) {

    /**
     * "English, Russian, Ukrainian" — the pack's real coverage, spelled out. Packs are named
     * after one language in Settings but carry three, and someone who dictates Marathi would
     * never find it behind a row labelled only "Hindi".
     */
    val languageLabel: String get() = languages.joinToString(", ") { DictationLanguage.label(it) }

    fun modelDir(context: Context): File =
        File(File(context.filesDir, "models"), dirName).apply { mkdirs() }

    /** The inflated recognizer. tinyasr cannot read the published `.gz` directly. */
    fun asrFile(context: Context): File = File(modelDir(context), "model.tzf")

    fun supports(language: String): Boolean = DictationLanguage.normalize(language) in languages

    fun isReady(context: Context): Boolean =
        asrFile(context).length() > minInflatedBytes &&
            TinyAsrModelManager.vadFile(context).length() > TinyAsrModelManager.MIN_VAD_BYTES

    /**
     * Download and inflate this pack plus the shared VAD and paragraph models.
     *
     * The published artifacts are gzipped and tinyasr wants them raw, so each is fetched to
     * `<name>.gz`, inflated, and the archive deleted — peak disk is roughly pack size x2
     * (~70 MB for English), transient.
     */
    suspend fun download(context: Context, onProgress: (Float) -> Unit) = withContext(Dispatchers.IO) {
        if (isReady(context)) { onProgress(1f); return@withContext }
        val dir = modelDir(context)
        // Small shared files first; the recognizer is ~97% of the bytes and the only one
        // whose progress is worth showing.
        TinyAsrModelManager.fetchInflating(
            TinyAsrModelManager.url(TinyAsrModelManager.VAD_REMOTE),
            TinyAsrModelManager.vadFile(context),
        ) {}
        TinyAsrModelManager.fetchInflating(
            TinyAsrModelManager.url(TinyAsrModelManager.PARA_REMOTE),
            TinyAsrModelManager.paraFile(context),
        ) {}
        TinyAsrModelManager.fetchInflating(
            TinyAsrModelManager.url(packFile),
            File(dir, "model.tzf"),
            onProgress,
        )
        if (!isReady(context)) {
            throw IllegalStateException("$label pack looks incomplete after download.")
        }
        onProgress(1f)
    }

    /** Delete this pack's recognizer. Shared VAD/para files are left for the other packs. */
    suspend fun delete(context: Context): Long = withContext(Dispatchers.IO) {
        ModelDownloader.deleteWithSidecars(asrFile(context))
    }
}

/**
 * Registry and shared files for the tinyasr on-device engine.
 *
 * tinyasr (Apache-2.0) is a third local engine beside whisper.cpp and Parakeet. It earns its
 * place on two measurements, both Tier-1:
 *
 *  - **Hotword biasing that helps.** With an 11-noun seed lexicon at score 4.0, entity recall
 *    rose and WER *fell* 0.242 -> 0.219, and `"github.com slash open whisper slash app"`
 *    decoded as `"github.com slash OpenWispr slash app"`. Whisper's `initial_prompt` does the
 *    opposite (0.28 -> 0.30). The difference is mechanical: tinyasr refunds partial hotword
 *    matches on failure, so biasing cannot tax audio that does not contain the phrase.
 *  - **Hindi.** Upstream reports FLEURS WER 10.4 against Apple's 26.1 and ML Kit's 26.5.
 *    Hindi currently falls all the way back to Whisper here.
 *
 * It also emits punctuation, capitalization and numerals itself.
 */
object TinyAsrModelManager {

    private const val TAG = "TinyAsrModels"

    /** Pinned so a pack change is a deliberate, reviewable commit rather than a silent swap. */
    private const val REPO = "TelegramMessenger/tinyasr"

    internal const val VAD_REMOTE = "silero_vad.onnx.gz"
    internal const val PARA_REMOTE = "tinypar.tpar.gz"

    internal const val MIN_VAD_BYTES = 1_500_000L

    internal fun url(file: String) = "https://huggingface.co/$REPO/resolve/main/models/$file"

    /** Shared across packs: one copy under `filesDir/models/tinyasr-shared/`. */
    private fun sharedDir(context: Context): File =
        File(File(context.filesDir, "models"), "tinyasr-shared").apply { mkdirs() }

    fun vadFile(context: Context): File = File(sharedDir(context), "silero_vad.onnx")

    /** Optional paragraph splitter; only affects text over ~300 characters. */
    fun paraFile(context: Context): File = File(sharedDir(context), "tinypar.tpar")

    /**
     * Fetch a gzipped artifact and inflate it to [target]. The `.gz` is removed afterwards.
     * Skipped entirely when [target] is already present and non-trivial.
     */
    internal suspend fun fetchInflating(
        url: String,
        target: File,
        onProgress: (Float) -> Unit,
    ) = withContext(Dispatchers.IO) {
        if (target.length() > 0L) { onProgress(1f); return@withContext }
        val gz = File(target.parentFile, target.name + ".gz")
        ModelDownloader.fetch(url, gz, onProgress)
        // Inflate to a temp file so a crash mid-write never leaves a truncated model that
        // isReady() would accept.
        val tmp = File(target.parentFile, target.name + ".part")
        try {
            GZIPInputStream(gz.inputStream().buffered()).use { input ->
                tmp.outputStream().buffered().use { out -> input.copyTo(out) }
            }
            if (!tmp.renameTo(target)) throw IllegalStateException("could not finalize ${target.name}")
        } finally {
            tmp.delete()
            ModelDownloader.deleteWithSidecars(gz)
        }
        Log.i(TAG, "inflated ${target.name} (${target.length()} bytes)")
    }

    /**
     * English, via upstream's `en-ru-uk` grouping. Upstream reports English FLEURS WER 7.8,
     * a shade behind Apple Speech's 7.4 — so this is *not* an automatic English upgrade over
     * the engines already here, and it is not the local default. It is selected explicitly.
     */
    val ENGLISH = TinyAsrPack(
        modelId = "tinyasr-en",
        label = "tinyasr English",
        sizeLabel = "~38 MB",
        packFile = "en-ru-uk.tzf.gz",
        dirName = "tinyasr-en-ru-uk",
        languages = setOf("en", "ru", "uk"),
        minInflatedBytes = 30L * 1024 * 1024,
    )

    /**
     * Hindi, Marathi and Urdu. The clearest win in the set: these currently fall back to
     * Whisper, which upstream's numbers beat by roughly 2.5x on Hindi.
     */
    val HINDI = TinyAsrPack(
        modelId = "tinyasr-hi",
        label = "tinyasr Hindi",
        sizeLabel = "~36 MB",
        packFile = "hi-mr-ur.tzf.gz",
        dirName = "tinyasr-hi-mr-ur",
        languages = setOf("hi", "mr", "ur"),
        minInflatedBytes = 30L * 1024 * 1024,
    )

    val ALL = listOf(ENGLISH, HINDI)

    fun forId(modelId: String): TinyAsrPack? = ALL.firstOrNull { it.modelId == modelId }

    /** The pack that can transcribe [language], or null if none can. */
    fun forLanguage(language: String): TinyAsrPack? = ALL.firstOrNull { it.supports(language) }

    fun isReady(context: Context, modelId: String): Boolean =
        forId(modelId)?.isReady(context) ?: false
}
