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
    /**
     * Script-locked decoding modes the pack also exposes, e.g. `hi-Deva`. Kept separate from
     * [languages] because these are never values of [Settings.sttLanguage] — they are only
     * ever something [decodeLanguage] asks the recognizer for.
     */
    private val scriptedLanguages: Set<String> = emptySet(),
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

    /**
     * The code to hand the recognizer for a dictation [language].
     *
     * The Hindi pack does not expose three languages but five:
     * `[hi, hi-Deva, mr, mr-Deva, ur]`. The bare code and the `-Deva` code are different
     * decoding modes, not aliases, and the difference is visible in the output:
     *
     * | mode      | "मुझे यह project कल तक पूरा करना है"                      |
     * |-----------|----------------------------------------------------------|
     * | `hi`      | मुझे यह **project** कल तक पूरा करना है.   (code-switching) |
     * | `hi-Deva` | मुझे यह **प्रोजेक्ट** कल तक पूरा करना है। (script-locked)  |
     *
     * We ask for the script-locked mode. Someone who set their language to Hindi asked for
     * Hindi, Whisper has always answered in Devanagari, and on real Hindi audio `hi-Deva`
     * scored 0.000 WER against pure-Devanagari references where `hi` scored 0.148 — all of it
     * loanword script rather than misheard words. It also emits the danda (।) rather than a
     * full stop.
     *
     * The code-switching mode is genuinely interesting and is the closest thing we have to the
     * Hinglish behaviour `scratch/spec-hinglish-finetune.md` is chasing, but shipping it as
     * plain "Hindi" would surprise, so it stays a separate decision rather than a side effect.
     */
    fun decodeLanguage(language: String): String {
        val code = DictationLanguage.normalize(language)
        val scripted = "$code-${TinyAsrModelManager.DEFAULT_SCRIPTS[code] ?: return code}"
        return if (scripted in scriptedLanguages) scripted else code
    }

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
        ModelDownloader.deleteWithSidecars(asrFile(context)).also {
            if (_downloadState.value == "done") _downloadState.value = "idle"
        }
    }

    // --- Lifecycle-independent download, mirroring [ParakeetBundle] ---
    // Onboarding can hand a device this pack (see [DeviceFit]), and onboarding finishes by
    // closing its Activity, which cancels anything scoped to that composition. So the download
    // lives on the pack and any screen merely observes it.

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
                Log.w("TinyAsrModels", "download failed for $modelId", t)
                _downloadError.value = t.message ?: "Download failed"
                _downloadState.value = "error"
            }
        }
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
        sizeLabel = "~43 MB",
        packFile = "hi-mr-ur.tzf.gz",
        dirName = "tinyasr-hi-mr-ur",
        languages = setOf("hi", "mr", "ur"),
        // Verified against the loaded pack on a Pixel 7, which reports
        // langs=["hi", "hi-Deva", "mr", "mr-Deva", "ur"]. Urdu has no scripted variant.
        scriptedLanguages = setOf("hi-Deva", "mr-Deva"),
        minInflatedBytes = 30L * 1024 * 1024,
    )

    val ALL = listOf(ENGLISH, HINDI)

    /**
     * Languages where tinyasr is the *default*, not merely available.
     *
     * Deliberately not every language the packs cover. Measured head-to-head on the 22-clip
     * Tier-1 set, same scorer, same audio:
     *
     * | engine                  | size   | WER   | entity recall |
     * |-------------------------|--------|-------|---------------|
     * | whisper tiny.en         | ~75MB  | 0.279 | 27%           |
     * | whisper base.en         | ~142MB | 0.167 | 44%           |
     * | tinyasr, no bias        | ~38MB  | 0.197 | 33%           |
     * | tinyasr + 11-noun seed  | ~38MB  | 0.167 | 38%           |
     * | Parakeet v2             | ~631MB | 0.197 | 50%           |
     * | Parakeet v2 + hotwords  | ~631MB | 0.202 | 50%           |
     *
     * So for **English** tinyasr is not a clear upgrade: unbiased it ties Parakeet on WER and
     * loses on names, and a fresh install has an empty lexicon, so unbiased is the number that
     * applies. English stays on Parakeet (and on whisper base at the compact tier) and is
     * chosen explicitly by anyone who wants the biasing.
     *
     * For **Hindi, Marathi and Urdu** there is nothing to lose to: Parakeet has no pack for
     * them at all, so today they fall all the way back to Whisper, which upstream's FLEURS
     * figures beat by roughly 2.5x (10.4 against 26.1) at a quarter of the download. That is
     * the default worth flipping.
     *
     * **Russian and Ukrainian** are left on Parakeet v3 only because this bench set is English
     * and nothing here measures them; they are the obvious next thing to test, not a judgement.
     */
    val DEFAULT_LANGUAGES: Set<String> = setOf("hi", "mr", "ur")

    /**
     * Script to request per language, where the pack offers a choice. See
     * [TinyAsrPack.decodeLanguage] for why script-locked wins over code-switching.
     */
    internal val DEFAULT_SCRIPTS: Map<String, String> = mapOf("hi" to "Deva", "mr" to "Deva")

    /**
     * The pack that should serve [language] without the user having chosen it, or null when
     * tinyasr is merely *available* for that language rather than the best thing we have.
     */
    fun defaultFor(language: String): TinyAsrPack? =
        if (DictationLanguage.normalize(language) in DEFAULT_LANGUAGES) forLanguage(language) else null

    fun forId(modelId: String): TinyAsrPack? = ALL.firstOrNull { it.modelId == modelId }

    /** The pack that can transcribe [language], or null if none can. */
    fun forLanguage(language: String): TinyAsrPack? = ALL.firstOrNull { it.supports(language) }

    fun isReady(context: Context, modelId: String): Boolean =
        forId(modelId)?.isReady(context) ?: false

    /**
     * Every file name tinyasr owns under `filesDir/models/`, so [ModelDownloader.sweepOrphans]
     * can tell an in-flight tinyasr download from a retired model's litter.
     *
     * Both the inflated name and the `.gz` it arrives as have to be here. The sweep works on
     * base names with a sidecar suffix stripped, and tinyasr produces two kinds: `model.tzf.gz
     * .part` while downloading, and `model.tzf.part` while inflating. Miss either and the sweep
     * deletes a file that is being written — the download loses its resume point, or the
     * inflate loses its output mid-copy.
     */
    fun managedFiles(): List<String> = buildList {
        for (name in listOf("model.tzf", "silero_vad.onnx", "tinypar.tpar")) {
            add(name)
            add("$name.gz")
        }
    }
}
