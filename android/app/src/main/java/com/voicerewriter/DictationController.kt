package com.voicerewriter

import android.content.Context
import android.content.pm.PackageManager
import com.voicerewriter.textproc.AppContext
import com.voicerewriter.textproc.TextProcessingConfig
import com.voicerewriter.textproc.TextProcessor
import com.voicerewriter.textproc.VocabCorrector
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.onCompletion
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * The dictation pipeline — mic, transcription, personal vocab, deterministic cleanup, LLM
 * polish — with no UI and no Activity. See `scratch/spec-ime.md` Phase A0.
 *
 * ## Why this exists
 *
 * All of this used to live inside `RewriteActivity.VoiceSheet()`, a single ~580-line
 * `@Composable` holding the state machine in sixteen `remember`ed variables. That shape makes
 * three things impossible:
 *
 *  1. **A keyboard cannot drive it.** An [android.inputmethodservice.InputMethodService] is
 *     not an Activity and has no composable scope, and it must not start an Activity to do the
 *     work — that takes window focus and detaches the `InputConnection` the whole IME exists
 *     to obtain.
 *  2. **A `RecognitionService` cannot drive it either**, for the same reason.
 *  3. **None of it can be tested.** The pipeline's decisions — which cleanup runs, when the
 *     LLM is skipped, when polish is rejected — were unreachable from a JVM test while sealed
 *     inside a composable, and measured 2026-11-19 the dictation path had *zero* test
 *     coverage. Everything green in the suite is a pure helper.
 *
 * So the engine moves here and the clients get thin. Delivery is deliberately **not** this
 * class's job: it finishes a take by emitting [Take] and lets the caller decide where the text
 * goes — `commitText` for the IME, the accessibility service or clipboard for the bubble, a
 * result bundle for a recognizer.
 *
 * ## What stays outside, and why
 *
 * - **The microphone permission.** This class requires it already granted and reports
 *   [Stage.ERROR] if it is not. A service cannot request a runtime permission, so the IME will
 *   have to detect that case and hand off to the app — a Phase B design question, called out
 *   here because it is the one real asymmetry between the clients.
 * - **Review, editing and the countdown.** UI, and specific to the sheet.
 * - **History and corpus writes.** Whether a take counts as "edited" is something only the UI
 *   knows, so the caller supplies that and calls [record]. The logic itself lives here so it
 *   stays identical across clients.
 *
 * ## Status
 *
 * **A0: nothing calls this yet.** It is deliberately additive so that no existing behaviour
 * can regress while it is reviewed. A1 adds characterisation tests against it — the step that
 * makes the swap safe — and A2 rewires `VoiceSheet` and deletes the duplicate.
 */
class DictationController(
    context: Context,
    private val scope: CoroutineScope,
) {
    private val appContext: Context = context.applicationContext

    enum class Stage { IDLE, WAITING_MODEL, RECORDING, TRANSCRIBING, CORRECTING, REVIEW, ERROR }

    /**
     * A finished dictation, handed to the caller for delivery.
     *
     * [transcript] is the raw recognizer output and [text] the post-pipeline result; both are
     * needed because history records the pair, and the correction corpus learns from the
     * difference between what the pipeline produced and what the user kept.
     */
    data class Take(
        val transcript: String,
        val text: String,
        val durationSec: Int,
        val onDevice: Boolean,
        val category: AppContext.Category,
        val hostPackage: String?,
        val pendingId: String?,
    )

    /** Optional live feedback during recording — the floating bubble, for clients that have one. */
    interface Feedback {
        fun onRecordingStarted()
        fun onAmplitude(raw: Int)
        fun onRecordingStopped()
    }

    private val _stage = MutableStateFlow(Stage.IDLE)
    val stage: StateFlow<Stage> = _stage.asStateFlow()

    /** Raw recognizer output, published as soon as it arrives so a UI can show it immediately. */
    private val _transcript = MutableStateFlow("")
    val transcript: StateFlow<String> = _transcript.asStateFlow()

    /** The LLM polish buffer, appended to as tokens stream in. */
    private val _output = MutableStateFlow("")
    val output: StateFlow<String> = _output.asStateFlow()

    private val _error = MutableStateFlow<String?>(null)
    val error: StateFlow<String?> = _error.asStateFlow()

    /** A soft, non-blocking note — e.g. polish failed and the cleaned text is being used. */
    private val _notice = MutableStateFlow<String?>(null)
    val notice: StateFlow<String?> = _notice.asStateFlow()

    /** Perceptual 0..1 levels for a waveform, newest last, capped at [AMP_WINDOW]. */
    private val _amps = MutableStateFlow<List<Float>>(emptyList())
    val amps: StateFlow<List<Float>> = _amps.asStateFlow()

    /** Called once per completed take. The caller delivers the text and may then call [record]. */
    var onTake: ((Take) -> Unit)? = null

    /** Live recording feedback. Null for a client with no bubble, such as the IME. */
    var feedback: Feedback? = null

    private val recorder = AudioRecorder(appContext)

    /** Transcribes the current take in pieces while it records; see [LiveTranscriber]. */
    private var live: LiveTranscriber? = null
    private var streamJob: Job? = null
    private var ampJob: Job? = null

    private var pendingId: String? = null
    private var hostPackage: String? = null
    private var category: AppContext.Category = AppContext.Category.GENERIC
    private var recStartMs = 0L
    private var durationSec = 0
    private var pushToTalk = false

    private companion object {
        const val MODEL_WAIT_TIMEOUT_MS = 25_000L
        const val AMP_WINDOW = 56
        const val AMP_POLL_MS = 55L
        /** Below this, the LLM tends to harm rather than help. */
        const val MIN_POLISH_WORDS = 4
    }

    // ---------------- lifecycle ----------------

    /**
     * Begin a dictation. [hostPkg] is the target app, snapshotted by the caller *before* any
     * window of ours can take focus — by the time a dictation finishes, transient system
     * windows may have moved it, which used to mislabel history entries as "System UI".
     *
     * [holdToTalk] suppresses VAD: the finger lifting is the end of the take, and an auto-stop
     * firing on a mid-sentence pause would cut the user off while they are visibly still
     * holding the button down.
     */
    fun start(settings: Settings, hostPkg: String?, holdToTalk: Boolean = false) {
        if (!micGranted()) {
            fail("Microphone permission denied.")
            return
        }
        // Before engineReady: its WAITING_MODEL path re-enters start() from a coroutine using
        // these fields, so they have to be the *current* take's values and not the last one's.
        pushToTalk = holdToTalk
        hostPackage = hostPkg
        if (!engineReady(settings)) return // engineReady sets the stage/error, or waits

        _error.value = null; _notice.value = null
        _transcript.value = ""; _output.value = ""; _amps.value = emptyList()

        // "Keep history" off promises nothing is saved to disk. Clear anything an earlier
        // session left behind (e.g. a crash mid-dictation) before this one writes its own.
        if (!DictationHistory.keepHistory(appContext)) {
            val ctx = appContext
            Thread { runCatching { PendingAudio.purgeAll(ctx) } }.start()
        }
        // A previous take is no longer live. It keeps its audio and stays retryable from Home.
        pendingId?.let { PendingAudio.release(it) }
        pendingId = null

        recStartMs = System.currentTimeMillis()
        val useVad = settings.vadAutoStop && !holdToTalk
        live?.cancel()
        live = if (LiveTranscriber.applies(appContext, settings)) {
            LiveTranscriber(appContext, settings) {
                VocabRepository(appContext).get().let { v -> if (v.isEmpty()) null else VocabCorrector.biasPrompt(v) }
            }
        } else null
        recorder.onPiece = live?.let { l -> { piece: ShortArray -> l.submit(piece) } }
        try {
            recorder.start(vadAutoStop = useVad, onAutoStop = { stop(settings) })
        } catch (e: Exception) {
            live?.cancel(); live = null
            fail(e.message ?: "Couldn't start the mic.")
            return
        }
        _stage.value = Stage.RECORDING
        feedback?.onRecordingStarted()

        ampJob?.cancel()
        ampJob = scope.launch {
            while (isActive && recorder.isRecording) {
                val raw = recorder.amplitude()
                feedback?.onAmplitude(raw)
                _amps.value = (_amps.value + AudioRecorder.level(raw)).takeLast(AMP_WINDOW)
                delay(AMP_POLL_MS)
            }
        }
    }

    /** End the take and start transcribing it. No-op unless recording. */
    fun stop(settings: Settings) {
        if (_stage.value != Stage.RECORDING) return
        durationSec = ((System.currentTimeMillis() - recStartMs) / 1000L).toInt().coerceAtLeast(1)
        ampJob?.cancel()
        feedback?.onRecordingStopped()

        val samples = recorder.stop()
        // Pieces were cut and are decoding: hand the tail over. Otherwise drop the transcriber.
        val tail = recorder.tail
        // sttProvider is re-checked, not assumed: `live` was created from the settings at
        // start, and if the engine was switched to a cloud one mid-take, transcribe() takes the
        // SttEngine branch and would never finish() or cancel() this — leaving a non-daemon
        // "live-stt" thread decoding pieces for the rest of the process's life.
        val liveTake = live?.takeIf { tail != null && samples != null && settings.sttProvider == "local" }
        if (liveTake == null) live?.cancel()
        live = null
        if (samples == null) {
            fail("Didn't catch any audio. Tap and speak a little longer.")
            return
        }
        // Write-ahead: the take is on durable storage before the first transcription attempt,
        // on the on-device path too — that path used to hold the only copy in RAM, so any
        // failure or process death took the recording with it.
        val host = hostPackage.orEmpty()
        val rec = PendingAudio.begin(
            appContext, samples, durationSec,
            appPackage = host, appLabel = appLabel(host),
            sttProvider = settings.sttProvider, sttModel = settings.sttModel,
        )
        if (rec == null && settings.sttProvider != "local") {
            // The cloud upload needs a file and we just failed to write one — say so rather
            // than proceeding as if a recoverable copy existed.
            fail("Couldn't save the recording. Free up some storage and try again.")
            return
        }
        transcribe(settings, samples, rec?.id, liveTake, tail)
    }

    /** Re-run the saved audio, optionally after the user switched engine. */
    fun retry(settings: Settings) {
        val id = pendingId ?: return
        val samples = PendingAudio.samples(appContext, id)
        if (samples == null) {
            fail("That recording is no longer on this device.")
            return
        }
        transcribe(settings, samples, id)
    }

    /**
     * Abandon the dictation. [discardAudio] separates the two ways out: discarding is the user
     * throwing the take away, a terminal outcome, so the recording goes with it. Backing out
     * of an error is not — that audio stays on disk, retryable from Home.
     */
    fun cancel(discardAudio: Boolean = false) {
        streamJob?.cancel(); ampJob?.cancel()
        feedback?.onRecordingStopped()
        recorder.cancel()
        live?.cancel(); live = null
        pendingId?.let { id ->
            val ctx = appContext
            pendingId = null
            if (discardAudio) Thread { runCatching { PendingAudio.discard(ctx, id) } }.start()
            else PendingAudio.release(id)
        }
        _stage.value = Stage.IDLE
    }

    // ---------------- the pipeline ----------------

    /**
     * Transcribe a take and run it through cleanup. Shared by the first attempt and every
     * retry — a retry must not be a second, subtly different code path. [recId] names the
     * durable copy; the cloud backend uploads that exact file.
     */
    private fun transcribe(
        settings: Settings,
        samples: ShortArray,
        recId: String?,
        liveTake: LiveTranscriber? = null,
        tail: ShortArray? = null,
    ) {
        _error.value = null; _notice.value = null; _output.value = ""
        recId?.let { PendingAudio.claim(it) }
        pendingId = recId
        _stage.value = Stage.TRANSCRIBING
        streamJob = scope.launch {
            try {
                val vocab = VocabRepository(appContext).get()
                // Personal vocab biases decoding on both backends, then snaps remaining
                // near-misses afterward.
                val bias = if (vocab.isEmpty()) null else VocabCorrector.biasPrompt(vocab)
                val raw = if (settings.sttProvider == "local") {
                    suspend fun whole() = OnDeviceStt.transcribe(appContext, settings, WavIo.toFloats(samples), bias)
                    // Most of the take was decoded while it was spoken; only the tail is left.
                    // A failure there costs time, not words: decode the whole take instead.
                    if (liveTake != null && tail != null) {
                        try { liveTake.finish(tail) } catch (e: Exception) {
                            if (e is kotlinx.coroutines.CancellationException) throw e
                            android.util.Log.w("DictationController", "live transcription failed, decoding whole", e)
                            liveTake.cancel()
                            whole()
                        }
                    } else whole()
                } else {
                    SttEngine.transcribe(settings, PendingAudio.wavFile(appContext, recId!!), bias)
                }
                // On a transliterating model, protect the Hindi function words by name. Learned
                // entries like "mean", "by", "home" and "honey" otherwise swallow main, mein,
                // bhai, hoon and thik. Names still get corrected at any length, which a length
                // floor could not manage.
                val guardHindi = isTransliterating(settings)
                val text = if (vocab.isEmpty()) raw else VocabCorrector.correct(raw, vocab, guardHindi)
                if (text.isBlank()) fail("Empty transcript. Try again.") else process(settings, text)
            } catch (e: Exception) {
                // Deliberately does not touch the saved recording. This is exactly the failure
                // the write-ahead copy exists for; deleting it here is what used to turn a
                // transient error into permanently lost words.
                fail(friendlyError(e))
            }
        }
    }

    /** Cleanup, then optional LLM polish, then emit. Visible for A1's tests. */
    internal fun process(settings: Settings, spoken: String) {
        _transcript.value = spoken; _output.value = ""
        _error.value = null; _notice.value = null
        val host = hostPackage
        // App-context up front: drives code handling, the chat-period rule, and polish tone.
        category = AppContext.categoryFor(host, spoken)
        val isCode = category == AppContext.Category.CODE
        val cleaned = clean(settings, spoken, isCode)

        if (skipPolish(settings, cleaned, isCode)) {
            emit(settings, cleaned)
            return
        }
        _stage.value = Stage.CORRECTING
        val relaxed = RewriteEngine.hasSelfCorrection(spoken)
        streamJob = scope.launch {
            val tone = AppToneRepository(appContext).toneFor(category)
            // Show the model how THIS user likes their dictation cleaned, using their closest
            // past corrections as few-shot. Skipped at Light to keep it cheap.
            val examples = if (settings.polishLevel == PolishLevel.MEDIUM || settings.polishLevel == PolishLevel.FULL) {
                withContext(Dispatchers.IO) {
                    fewShotBlock(CorrectionCorpus.similar(appContext, cleaned, category.key, k = 2))
                }
            } else {
                ""
            }
            val prompt = buildString {
                append(Defaults.DICTATION_PROMPT)
                if (settings.polishLevel.instruction.isNotEmpty()) append("\n\n").append(settings.polishLevel.instruction)
                if (tone.isNotBlank()) append("\n\nTone for this app: ").append(tone)
                if (examples.isNotEmpty()) append("\n\n").append(examples)
            }
            collectInto(
                streamFor(settings, prompt, cleaned),
                onChunk = { _output.value += it },
                onError = {
                    // The polish is optional — never throw away a good transcript on its failure.
                    _notice.value = "Couldn't polish. Using the cleaned text."
                    emit(settings, cleaned)
                },
                onDone = {
                    // Content-preservation guard: if the model dropped too much or ballooned
                    // with invented content, fall back to the deterministic text.
                    val polished = RewriteEngine.cleanOutput(_output.value)
                    if (polished.isBlank() || !RewriteEngine.preservesContent(cleaned, polished, relaxed)) {
                        _notice.value = "Polish changed too much. Using the cleaned text."
                        emit(settings, cleaned)
                    } else {
                        emit(settings, dropChatTerminalPeriod(polished, category))
                    }
                },
            )
        }
    }

    /**
     * The deterministic stage, gated as the product gates it.
     *
     * It is English-shaped, not language-neutral: Capitalizer applies sentence case (Devanagari
     * has no case at all), FillerWordRemover hunts "um"/"uh", and the number and spoken-form
     * normalizers encode English conventions. Run on Hindi it degrades correct output rather
     * than improving it, so non-English dictation takes the raw transcript.
     *
     * The transliteration check catches what a language check alone cannot: romanized Hinglish
     * is Latin text produced while the decoder was told "en", so `isEnglish` says yes and the
     * English-shaped stage would run on "kal office mein meeting thi" — sentence-casing it,
     * hunting "um"/"uh" among Hindi function words, and normalizing numbers by English
     * convention. The script is Latin; the language is not English.
     */
    internal fun clean(settings: Settings, spoken: String, isCode: Boolean): String {
        val englishOnly = settings.deterministicCleanup &&
            DictationLanguage.isEnglish(settings.sttLanguage) &&
            !isTransliterating(settings)
        if (!englishOnly) return spoken
        val cleaned = TextProcessor.process(
            spoken,
            TextProcessingConfig(capitalizationEnabled = settings.autoCapitalize),
            isCodeContext = isCode,
        )
        return dropChatTerminalPeriod(cleaned, category)
    }

    /**
     * Whether to skip the LLM. Four independent reasons, each measured rather than assumed:
     *
     *  - polish off, or fewer than [MIN_POLISH_WORDS] words, where it harms more than helps;
     *  - code or terminal context below FULL, which the deterministic stage already handles;
     *  - the deterministic stage already produced line structure — once ListFormatter has
     *    turned a dictated enumeration into a multi-line numbered list, handing it to the tiny
     *    on-device model reflows it back onto one line;
     *  - a transliterating model. The cleanup model has never seen Hinglish: it is a 0.6B
     *    fine-tuned on English transcript cleanup, and measured 2026-10-06 it returned "Is baar
     *    main try karoonga..." as a three-item bullet list with most of the words gone.
     *    preservesContent() let it through, because the guard cannot tell a reformat from a
     *    rewrite in a language it also does not know.
     */
    internal fun skipPolish(settings: Settings, cleaned: String, isCode: Boolean): Boolean {
        val words = cleaned.trim().split(Regex("\\s+")).count { it.isNotBlank() }
        return !settings.llmPolishEnabled ||
            words < MIN_POLISH_WORDS ||
            (isCode && settings.polishLevel != PolishLevel.FULL) ||
            cleaned.contains('\n') ||
            isTransliterating(settings)
    }

    private fun emit(settings: Settings, text: String) {
        if (text.isBlank()) {
            // A blank result (cleanup or polish ate everything) must not look like success.
            fail("Nothing to insert. Try again.")
            return
        }
        _stage.value = Stage.REVIEW
        onTake?.invoke(
            Take(
                transcript = _transcript.value,
                text = text,
                durationSec = durationSec,
                onDevice = settings.sttProvider == "local",
                category = category,
                hostPackage = hostPackage,
                pendingId = pendingId,
            ),
        )
    }

    // ---------------- side effects the caller triggers ----------------

    /**
     * Log a finished take to the Home feed and the personalization corpus. The caller decides
     * [edited] — only the UI knows whether the user changed the text — but the shape of the
     * records lives here so it stays identical for every client.
     */
    fun record(take: Take, finalText: String, edited: Boolean) {
        if (finalText.isBlank()) return
        val pkg = take.hostPackage.orEmpty()
        val words = finalText.trim().split(Regex("\\s+")).count { it.isNotBlank() }
        val entry = DictationEntry(
            id = "${System.currentTimeMillis()}-${finalText.hashCode() and 0xffff}",
            timestamp = System.currentTimeMillis(),
            appPackage = pkg,
            appLabel = appLabel(pkg),
            durationSec = take.durationSec,
            words = words,
            accepted = !edited,
            onDevice = take.onDevice,
            before = take.transcript,
            after = finalText,
        )
        val ctx = appContext
        val sample = CorrectionSample(
            ts = System.currentTimeMillis(), category = take.category.key,
            cleaned = take.text, final = finalText, edited = edited,
        )
        Thread {
            runCatching { DictationHistory.record(ctx, entry) }
            runCatching { CorrectionCorpus.record(ctx, sample) }
        }.start()
    }

    /** Mark the durable copy settled, which makes it eligible for retention pruning. */
    fun settle(take: Take, finalText: String) {
        val id = take.pendingId ?: return
        pendingId = null
        val ctx = appContext
        Thread { runCatching { PendingAudio.settle(ctx, id, finalText) } }.start()
    }

    // ---------------- readiness ----------------

    private fun micGranted(): Boolean =
        appContext.checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED

    /**
     * True when we can start now. On-device may legitimately be mid-download — onboarding
     * starts it and deliberately doesn't wait — so that case sits on [Stage.WAITING_MODEL] and
     * begins the moment the model lands, rather than erroring.
     */
    private fun engineReady(settings: Settings): Boolean {
        if (settings.sttProvider != "local") {
            if (!settings.isSttConfigured) {
                fail("No speech-to-text key set. Open OpenWispr settings.")
                return false
            }
            return true
        }
        if (OnDeviceStt.isReady(appContext, settings.sttModel, settings.sttLanguage)) return true

        // Resolved through the language, not read off sttModel: a German user with "parakeet"
        // stored is waiting on the multilingual bundle, and kicking off the English one would
        // download 631MB that this dictation will never use. A Hindi user is waiting on a
        // tinyasr pack, which is why this goes through the engine-agnostic entry point.
        OnDeviceStt.ensureEngineDownloading(appContext, settings.sttModel, settings.sttLanguage)
        _error.value = null
        _stage.value = Stage.WAITING_MODEL
        scope.launch {
            val deadline = System.currentTimeMillis() + MODEL_WAIT_TIMEOUT_MS
            while (System.currentTimeMillis() < deadline) {
                delay(500)
                if (OnDeviceStt.isReady(appContext, settings.sttModel, settings.sttLanguage)) {
                    start(settings, hostPackage, pushToTalk)
                    return@launch
                }
            }
            fail("On-device model not downloaded. Open Settings → Voice → Download model.")
        }
        return false
    }

    /**
     * True when the engine this dictation actually used emits a transliterated script rather
     * than prose in the dictation language — today, the Hinglish fine-tune. Resolved through
     * [OnDeviceStt.resolveModel] rather than read off `settings.sttModel`, because that is what
     * decides which model ran. Cloud providers are never transliterating.
     */
    internal fun isTransliterating(settings: Settings): Boolean {
        if (settings.sttProvider != "local") return false
        val id = OnDeviceStt.resolveModel(appContext, settings.sttModel, settings.sttLanguage)
        if (OnDeviceStt.isParakeet(id)) return false
        return WhisperModelManager.model(id).isTransliterating
    }

    // ---------------- helpers ----------------

    private fun fail(message: String) {
        _error.value = message
        _stage.value = Stage.ERROR
    }

    private fun streamFor(s: Settings, prompt: String, text: String): Flow<String> =
        if (s.provider == "local") LocalLlmEngine.streamWithPrompt(appContext, s, prompt, text)
        else RewriteEngine.streamWithPrompt(s, prompt, text)

    private suspend fun collectInto(
        flow: Flow<String>,
        onChunk: (String) -> Unit,
        onError: (Throwable) -> Unit,
        onDone: () -> Unit,
    ) {
        var failed = false
        flow.catch { e -> failed = true; onError(e) }
            .onCompletion { cause -> if (cause == null && !failed) onDone() }
            .collect { chunk -> onChunk(chunk) }
    }

    /**
     * In chat/messaging apps, strip the single trailing full stop Whisper tends to add to a
     * short one-liner ("On my way." -> "On my way"). Only touches a *single-sentence* message
     * ending in a lone "." — never "!"/"?", never an ellipsis, and never multi-sentence text,
     * where the period is doing real work.
     */
    internal fun dropChatTerminalPeriod(text: String, cat: AppContext.Category): String {
        if (cat != AppContext.Category.CHAT && cat != AppContext.Category.SOCIAL) return text
        val t = text.trimEnd()
        if (!t.endsWith(".") || t.endsWith("..")) return text // keep ellipses
        val body = t.dropLast(1).trimEnd()
        if (body.isEmpty()) return text
        if (body.any { it == '.' || it == '!' || it == '?' || it == '\n' }) return text
        return body
    }

    /**
     * Render past corrections as a compact few-shot block for the polish prompt. Each example
     * is truncated so a couple of them can't blow the tiny model's context budget.
     */
    private fun fewShotBlock(samples: List<CorrectionSample>): String {
        val usable = samples.filter { it.cleaned.isNotBlank() && it.final.isNotBlank() }
        if (usable.isEmpty()) return ""
        fun clip(s: String) = s.trim().let { if (it.length > 240) it.take(240) + "…" else it }
        return buildString {
            append("Examples of how I like my dictation cleaned (raw, then the version I keep):")
            for (s in usable) {
                append("\nRaw: ").append(clip(s.cleaned))
                append("\nKept: ").append(clip(s.final))
            }
        }
    }

    private fun appLabel(pkg: String): String {
        if (pkg.isBlank()) return ""
        return runCatching {
            val pm = appContext.packageManager
            pm.getApplicationLabel(pm.getApplicationInfo(pkg, 0)).toString()
        }.getOrDefault(pkg)
    }

    /** Map a raw exception to plain, actionable copy. */
    internal fun friendlyError(e: Throwable): String {
        val msg = e.message ?: e.toString()
        val low = msg.lowercase()
        return when {
            e is java.net.UnknownHostException || e is java.net.ConnectException ||
                "unable to resolve host" in low || "failed to connect" in low ->
                "No connection. Check your network, or switch to on-device in Settings."
            e is java.net.SocketTimeoutException || "timeout" in low || "timed out" in low ->
                "That took too long. Try again."
            "401" in low || "403" in low || "unauthor" in low || "api key" in low || "invalid key" in low ->
                "Check your API key in Settings."
            else -> msg
        }
    }
}
