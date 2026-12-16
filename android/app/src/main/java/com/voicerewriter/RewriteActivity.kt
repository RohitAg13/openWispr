package com.voicerewriter

import android.Manifest
import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import com.voicerewriter.textproc.AppContext
import com.voicerewriter.textproc.TextProcessor
import com.voicerewriter.textproc.TextProcessingConfig
import com.voicerewriter.textproc.VocabCorrector
import com.voicerewriter.ui.BrandAmber
import com.voicerewriter.ui.BrandCoral
import com.voicerewriter.ui.BrandRose
import com.voicerewriter.ui.MarkCream
import com.voicerewriter.ui.OpenWisprTheme
import com.voicerewriter.ui.SunsetBrush
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.AssistChip
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.onCompletion
import kotlinx.coroutines.launch

class RewriteActivity : ComponentActivity() {

    companion object {
        /** How long a dictation waits on an in-flight model download before giving up. */
        private const val MODEL_WAIT_TIMEOUT_MS = 25_000L

        const val EXTRA_AUTO_RECORD = "com.voicerewriter.AUTO_RECORD"
        /** Hold-to-talk: the bubble is holding the gesture and its release ends the take. */
        const val EXTRA_PUSH_TO_TALK = "com.voicerewriter.PUSH_TO_TALK"

        /** Re-transcribe a saved recording instead of opening the mic (see [PendingAudio]). */
        const val EXTRA_RETRY_ID = "com.voicerewriter.RETRY_ID"

        /** Launch straight into a retry of the saved recording [id]. */
        fun retryIntent(context: Context, id: String): Intent =
            Intent(context, RewriteActivity::class.java)
                .putExtra(EXTRA_RETRY_ID, id)

        /**
         * How long the corrected text is shown before it auto-inserts — scaled to the
         * text length so there's always time to read it. Min 2s, up to 6s.
         */
        private fun editWindowMs(text: String): Long {
            val words = text.trim().split(Regex("\\s+")).count { it.isNotEmpty() }
            return (2000L + words * 110L).coerceIn(2000L, 6000L)
        }
    }

    private lateinit var repo: SettingsRepository
    private lateinit var audioRecorder: AudioRecorder

    /** Transcribes the current take in pieces while it records; see [LiveTranscriber]. */
    private var liveStt: LiveTranscriber? = null
    private val sourceState = mutableStateOf("") // selection (PROCESS_TEXT) or clipboard text
    private var readOnly: Boolean = false
    private var processTextMode: Boolean = false // launched from the selection toolbar
    private var voiceMode: Boolean = false        // launched from the bubble
    private var clipboardResolved: Boolean = false
    private var autoRecord: Boolean = false        // start recording on open (dictation)
    private var pushToTalk: Boolean = false        // hold-to-talk: bubble release ends the take
    private var retryId: String? = null            // re-transcribe this saved recording instead

    /**
     * The durable recording this sheet is working on, if any. Compose state so the error
     * screen can offer a retry the moment one exists; an activity field (not `remember`) so
     * [onDestroy] can hand it back for retry rather than stranding it as "in flight".
     */
    private var pendingId by mutableStateOf<String?>(null)

    /**
     * True when this dictation runs with no sheet at all — the bubble carries listening and
     * in-progress, and the text goes straight into the field. Resolved in [onCreate] rather
     * than from the async settings load, because the sheet's first frame would otherwise
     * appear before the setting arrived, which is the flash this is meant to remove.
     */
    private var chromeless = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        repo = SettingsRepository(applicationContext)
        audioRecorder = AudioRecorder(applicationContext)

        val processText = intent.getCharSequenceExtra(Intent.EXTRA_PROCESS_TEXT)
        if (processText != null) {
            processTextMode = true
            sourceState.value = processText.toString()
            readOnly = intent.getBooleanExtra(Intent.EXTRA_PROCESS_TEXT_READONLY, false)
        } else {
            voiceMode = true
            autoRecord = intent.getBooleanExtra(EXTRA_AUTO_RECORD, false)
            pushToTalk = intent.getBooleanExtra(EXTRA_PUSH_TO_TALK, false)
            retryId = intent.getStringExtra(EXTRA_RETRY_ID)
        }

        // A retry from Home keeps its sheet: there is no focused field behind it, so with no
        // sheet the result would land on the clipboard with nothing on screen to say so.
        chromeless = voiceMode && autoRecord && retryId == null &&
            runCatching { kotlinx.coroutines.runBlocking { !repo.get().reviewBeforeInsert } }
                .getOrDefault(false)

        // The theme dims whatever is behind the sheet. With no sheet that's a grey wash over
        // the user's app with nothing on it, so the dictation would look like a glitch.
        if (chromeless) {
            window.clearFlags(android.view.WindowManager.LayoutParams.FLAG_DIM_BEHIND)
            runCatching { window.setDimAmount(0f) }
        }

        setContent {
            OpenWisprTheme {
                when {
                    processTextMode ->
                        ChipRewriteSheet(
                            title = "Rewrite",
                            acceptLabel = if (readOnly) "Copy" else "Accept",
                            onAccept = ::accept,
                        )
                    else -> VoiceSheet()
                }
            }
        }
    }

    /**
     * The user's clipboard as it was before this dictation, snapshotted while our own window
     * holds focus.
     *
     * [OpenWisprAccessibilityService] needs this to put the clipboard back after its paste
     * fallback, and cannot read it for itself: from Android 10 only the focused app and the
     * active IME may *read* the clipboard, and a background accessibility service is neither.
     * That is measured, not assumed — on an Android 16 Pixel the read comes back null
     * (ClipboardAccessTest.a02), so a save/restore written inside the service would be a
     * silent no-op on every current device.
     *
     * Our recording sheet *is* the focused app for the few seconds a dictation takes, which
     * makes this the one point in the flow where the read is allowed. Writing was never
     * restricted, which is why the service can still put it back.
     */
    private var clipboardSnapshot: ClipData? = null

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        // Taken on every focus gain, before the early returns below: the freshest snapshot we
        // are allowed is the one from the last moment we had focus.
        if (hasFocus) clipboardSnapshot = runCatching {
            (getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager).primaryClip
        }.getOrNull()
        if (!hasFocus || clipboardResolved || !voiceMode) return
        sourceState.value = readClipboardText()
        clipboardResolved = true
    }

    override fun onDestroy() {
        super.onDestroy()
        audioRecorder.cancel()
        liveStt?.cancel()
        // Hand any unsettled recording back: with nothing live working on it, it reads as
        // unfinished and Home offers a retry. Nothing is written — absence of a result is
        // already the truth on disk.
        pendingId?.let { PendingAudio.release(it) }
    }

    private fun readClipboardText(): String {
        val cb = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        val clip = cb.primaryClip ?: return ""
        if (clip.itemCount == 0) return ""
        return clip.getItemAt(0).coerceToText(this)?.toString()?.trim().orEmpty()
    }

    /** PROCESS_TEXT path: replace the selection in place (or copy if read-only). */
    private fun accept(result: String) {
        if (!readOnly) {
            setResult(Activity.RESULT_OK, Intent().putExtra(Intent.EXTRA_PROCESS_TEXT, result))
        } else {
            setClipboard(result)
            setResult(Activity.RESULT_CANCELED)
        }
        finish()
    }

    /** Voice path: hand the result to the accessibility service (auto-insert) and close. */
    private fun acceptVoice(result: String) {
        // No toast on the clipboard fallback: users who skipped Accessibility chose the
        // clipboard deliberately, so being told about it after every single dictation (and
        // nudged to grant the permission again) is nagging, not information.
        val enqueued = OpenWisprAccessibilityService.enqueueInsert(result, clipboardSnapshot)
        if (!enqueued) setClipboard(result)
        LastDictation.set(this, result)
        // Delivery is confirmed — inserted, or on the clipboard where the user can reach it —
        // and the transcript is already in history. Only now is the recording settled, which
        // is what makes it eligible for retention pruning.
        pendingId?.let { id ->
            val ctx = applicationContext
            pendingId = null
            Thread { runCatching { PendingAudio.settle(ctx, id, result) } }.start()
        }
        postFixNotification()
        setResult(Activity.RESULT_CANCELED)
        finish()
    }

    /**
     * Host app captured the moment recording starts. Read this (not the live
     * [OpenWisprAccessibilityService.lastHostPackage]) downstream — by the time a
     * dictation finishes, transient system windows may have moved focus, which used
     * to mislabel entries as "System UI".
     */
    private var dictationHostPkg: String? = null

    /** App context of the in-flight dictation, captured in [process] for corpus tagging. */
    private var dictationCategory: AppContext.Category = AppContext.Category.GENERIC

    /**
     * Save an accepted dictation to the personalization corpus (off-thread). [cleaned] is
     * what the pipeline produced; [final] is what the user kept — equal when they didn't edit.
     */
    private fun recordCorpus(cleaned: String, final: String, edited: Boolean) {
        val ctx = applicationContext
        val cat = dictationCategory.key
        Thread {
            runCatching {
                CorrectionCorpus.record(ctx, CorrectionSample(
                    ts = System.currentTimeMillis(), category = cat,
                    cleaned = cleaned, final = final, edited = edited,
                ))
            }
        }.start()
    }

    /**
     * Render past corrections as a compact few-shot block for the polish prompt. Each
     * example is truncated so a couple of them can't blow the tiny model's context budget.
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

    /** Log a finished dictation to the Home feed (off-thread; no-op when history is disabled). */
    private fun recordHistory(before: String, after: String, durationSec: Int, edited: Boolean, onDevice: Boolean) {
        if (after.isBlank()) return
        val pkg = (dictationHostPkg ?: OpenWisprAccessibilityService.lastHostPackage).orEmpty()
        val label = appLabel(pkg)
        val words = after.trim().split(Regex("\\s+")).count { it.isNotBlank() }
        val entry = DictationEntry(
            id = "${System.currentTimeMillis()}-${after.hashCode() and 0xffff}",
            timestamp = System.currentTimeMillis(),
            appPackage = pkg,
            appLabel = label,
            durationSec = durationSec,
            words = words,
            accepted = !edited,
            onDevice = onDevice,
            before = before,
            after = after,
        )
        val ctx = applicationContext
        Thread { runCatching { DictationHistory.record(ctx, entry) } }.start()
    }

    /**
     * In chat/messaging apps, strip the single trailing full stop Whisper tends to add to a
     * short one-liner ("On my way." -> "On my way"). Only touches a *single-sentence* message
     * ending in a lone "." — never "!"/"?", never an ellipsis, and never multi-sentence text
     * (where the period is doing real work). Question/exclamation marks are left untouched.
     */
    private fun dropChatTerminalPeriod(text: String, category: AppContext.Category): String {
        if (category != AppContext.Category.CHAT && category != AppContext.Category.SOCIAL) return text
        val t = text.trimEnd()
        if (!t.endsWith(".") || t.endsWith("..")) return text // keep ellipses
        val body = t.dropLast(1).trimEnd()
        if (body.isEmpty()) return text
        // Only for a single sentence — bail if there's another terminator or a line break inside.
        if (body.any { it == '.' || it == '!' || it == '?' || it == '\n' }) return text
        return body
    }

    private fun appLabel(pkg: String): String {
        if (pkg.isBlank()) return "Dictation"
        return runCatching {
            val pm = packageManager
            pm.getApplicationLabel(pm.getApplicationInfo(pkg, 0)).toString()
        }.getOrDefault(pkg.substringAfterLast('.').replaceFirstChar { it.uppercase() })
    }

    /** Quiet, replace-in-place notification: tap to fix a mis-heard word. */
    private fun postFixNotification() {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as android.app.NotificationManager
        // On Android 13+ this silently no-ops without POST_NOTIFICATIONS — skip cleanly.
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        ) return
        val channelId = "dictation_fix"
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) {
            val ch = android.app.NotificationChannel(
                channelId, "Dictation corrections", android.app.NotificationManager.IMPORTANCE_LOW,
            ).apply { description = "Tap to fix a mis-heard name after dictation." }
            nm.createNotificationChannel(ch)
        }
        val pi = android.app.PendingIntent.getActivity(
            this, 0, Intent(this, FixDictationActivity::class.java),
            android.app.PendingIntent.FLAG_IMMUTABLE or android.app.PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val notif = androidx.core.app.NotificationCompat.Builder(this, channelId)
            .setSmallIcon(R.drawable.ic_aperture)
            .setContentTitle("Dictated ✓")
            .setContentText("Got a name wrong? Tap to fix.")
            .setPriority(androidx.core.app.NotificationCompat.PRIORITY_LOW)
            .setContentIntent(pi)
            .setOnlyAlertOnce(true)
            .setAutoCancel(true)
            .build()
        runCatching { nm.notify(42, notif) }
    }

    private fun setClipboard(text: String) {
        val cb = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        cb.setPrimaryClip(ClipData.newPlainText("rewrite", text))
    }

    /**
     * Teach the dictionary from an inline edit (wrong→right for the words the user
     * fixed). Fire-and-forget on a worker thread so it survives this activity
     * finishing right after insert.
     */
    private fun learnFromEditAsync(original: String, edited: String) {
        if (original == edited) return
        val ctx = applicationContext
        Thread {
            runCatching { kotlinx.coroutines.runBlocking { VocabRepository(ctx).learnFromEdit(original, edited) } }
        }.start()
    }

    private fun streamFor(s: Settings, prompt: String, text: String): kotlinx.coroutines.flow.Flow<String> =
        if (s.provider == "local") LocalLlmEngine.streamWithPrompt(applicationContext, s, prompt, text)
        else RewriteEngine.streamWithPrompt(s, prompt, text)

    /** Map a raw exception to plain, actionable copy for the sheet. */
    private fun friendlyError(e: Throwable): String {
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

    private fun llmReady(s: Settings): Boolean =
        if (s.provider == "local") LlmModelManager.isReady(this, s.model) else s.isConfigured

    /**
     * A downloaded on-device engine that *isn't* the one that just failed, as `id to label`.
     * Parakeet and Whisper fail on different things, so re-running the saved audio on the
     * other one genuinely rescues transcripts — and on-device it costs nothing but a few
     * seconds. Null when the user only has one engine, or is on a cloud provider.
     */
    /**
     * True when the engine this dictation actually used emits a transliterated script rather
     * than prose in the dictation language — today, the Hinglish fine-tune. Resolved through
     * [OnDeviceStt.resolveModel] rather than read off `settings.sttModel`, because that is what
     * decides which model ran. Cloud providers are never transliterating.
     */
    private fun isTransliteratingModel(s: Settings): Boolean {
        if (s.sttProvider != "local") return false
        val id = OnDeviceStt.resolveModel(this, s.sttModel, s.sttLanguage)
        if (OnDeviceStt.isParakeet(id)) return false
        return WhisperModelManager.model(id).isTransliterating
    }

    private fun altOnDeviceEngine(s: Settings): Pair<String, String>? {
        if (s.sttProvider != "local") return null
        val current = OnDeviceStt.resolveModel(this, s.sttModel, s.sttLanguage)
        if (!OnDeviceStt.isParakeet(current)) {
            // Only offer a bundle that can actually transcribe this language. Previously this
            // offered Parakeet to anyone on Whisper, including a Hindi user — whom the
            // English-only bundle cannot serve at all.
            val alt = ParakeetModelManager.forLanguage(s.sttLanguage)
            return if (alt != null && alt.isReady(this)) alt.modelId to "Parakeet" else null
        }
        // GENERIC, not MODELS: the alternate engine is a general-purpose fallback, and the
        // Hinglish fine-tune would answer an English dictation in romanized Hindi.
        return WhisperModelManager.GENERIC
            .firstOrNull { WhisperModelManager.isReady(this, it.id) }
            ?.let { it.id to "Whisper" }
    }

    // ---------------- voice dictation sheet ----------------

    private enum class Stage { IDLE, WAITING_MODEL, RECORDING, TRANSCRIBING, CORRECTING, REVIEW, ERROR }

    @Composable
    private fun VoiceSheet() {
        val scope = rememberCoroutineScope()
        val haptics = LocalHapticFeedback.current
        // Both bundles, because which one this user is waiting on depends on settings that
        // aren't loaded yet at this point in the composition.
        val parakeetEnPct by ParakeetModelManager.ENGLISH.downloadProgress.collectAsState()
        val parakeetMlPct by ParakeetModelManager.MULTILINGUAL.downloadProgress.collectAsState()

        var settings by remember { mutableStateOf<Settings?>(null) }
        var stage by remember { mutableStateOf(Stage.IDLE) }
        var transcript by remember { mutableStateOf("") }   // raw STT (shown immediately)
        var output by remember { mutableStateOf("") }       // LLM streaming buffer
        var finalText by remember { mutableStateOf("") }    // corrected text to insert
        var error by remember { mutableStateOf<String?>(null) }
        var notice by remember { mutableStateOf<String?>(null) }  // soft, non-blocking note in REVIEW
        var streamJob by remember { mutableStateOf<Job?>(null) }
        var ampJob by remember { mutableStateOf<Job?>(null) }
        var pendingStart by remember { mutableStateOf(false) }
        var editing by remember { mutableStateOf(false) }
        var editText by remember { mutableStateOf("") }
        var countdown by remember { mutableStateOf(1f) }
        var recStartMs by remember { mutableStateOf(0L) }
        var durationSec by remember { mutableStateOf(0) }
        val amps = remember { mutableStateListOf<Float>() }
        val editFocus = remember { FocusRequester() }

        val micPermission = rememberLauncherForActivityResult(
            ActivityResultContracts.RequestPermission()
        ) { granted ->
            if (granted) pendingStart = true
            else { error = "Microphone permission denied."; stage = Stage.ERROR }
        }

        fun toReview(text: String) {
            // A blank result (e.g. cleanup or polish ate everything) should not leave an empty sheet.
            if (text.isBlank()) { error = "Nothing to insert. Try again."; stage = Stage.ERROR; return }
            finalText = text; editText = text; countdown = 1f; editing = false
            // Dictation goes straight into the field unless the user asked to review first.
            // Inserting *is* the review: the text lands where they're already looking, with more
            // context than a sheet can give, and without spending editWindowMs() on every take.
            //
            // Only the voice path. A retry from Home has no focused field to insert into, so its
            // result would vanish onto the clipboard with nothing shown — it keeps the sheet.
            val s = settings
            if (autoRecord && s != null && !s.reviewBeforeInsert) {
                recordHistory(transcript, text, durationSec, edited = false,
                    onDevice = s.sttProvider == "local")
                recordCorpus(text, text, edited = false)
                acceptVoice(text)
                return
            }
            stage = Stage.REVIEW
        }

        fun process(s: Settings, spoken: String) {
            transcript = spoken; output = ""; error = null; notice = null
            val host = dictationHostPkg ?: OpenWisprAccessibilityService.lastHostPackage
            // App-context up front: drives code handling, the chat-period rule, and polish tone.
            val category = AppContext.categoryFor(host, spoken)
            dictationCategory = category
            val isCode = category == AppContext.Category.CODE
            // The deterministic stage is English-shaped, not language-neutral: Capitalizer applies
            // sentence case (Devanagari has no case at all), FillerWordRemover hunts "um"/"uh",
            // NumberNormalizer and SpokenFormNormalizer encode English spoken conventions. Run on
            // Hindi it degrades correct output rather than improving it, so non-English dictation
            // takes the raw transcript. Per-language rules would be their own project.
            // The second clause catches what a language check alone cannot. Romanized Hinglish
            // is Latin text produced while the decoder was told "en", so `isEnglish` says yes
            // and the English-shaped stage would run on "kal office mein meeting thi" —
            // sentence-casing it, hunting "um"/"uh" among Hindi function words, and normalizing
            // numbers by English convention. The script is Latin; the language is not English.
            val englishOnlyCleanup = s.deterministicCleanup &&
                DictationLanguage.isEnglish(s.sttLanguage) &&
                !isTransliteratingModel(s)
            val cleaned0 = if (englishOnlyCleanup)
                TextProcessor.process(
                    spoken,
                    TextProcessingConfig(capitalizationEnabled = s.autoCapitalize),
                    isCodeContext = isCode,
                ) else spoken
            // Chat/messaging: drop the trailing full stop Whisper adds to short one-liners — a
            // period on a single casual message reads as terse/formal, which people don't want.
            val cleaned = if (englishOnlyCleanup) dropChatTerminalPeriod(cleaned0, category) else cleaned0
            // Guards: skip the LLM where it tends to
            // harm rather than help — polish off, very short input, or code/terminal context
            // (the deterministic stage already handles those; code only goes to the LLM at FULL).
            val wordCount = cleaned.trim().split(Regex("\\s+")).count { it.isNotBlank() }
            // Skip the LLM when the deterministic stage already produced line structure: once
            // ListFormatter has turned a dictated enumeration into a multi-line numbered list
            // (or "new line"/"new paragraph" into real breaks), handing it to the tiny on-device
            // model reflows it back onto one line. Keep the structured text verbatim.
            val deterministicStructure = cleaned.contains('\n')
            // The cleanup model has never seen Hinglish. It is a 0.6B fine-tuned on English
            // transcript cleanup, and on romanized Hindi it does not polish, it mangles:
            // measured 2026-10-06, "Is baar main try karoonga ki main vaise chizen bataoon jo
            // main user leni bolta hoon" came back as a three-item bullet list with most of the
            // words gone. preservesContent() let it through, because the guard cannot tell a
            // reformat from a rewrite in a language it also does not know. Until there is a
            // Hinglish-capable cleanup model, the transcript is better off untouched.
            if (!s.llmPolishEnabled || wordCount < 4 || (isCode && s.polishLevel != PolishLevel.FULL) ||
                deterministicStructure || isTransliteratingModel(s)) {
                toReview(cleaned); return
            }
            stage = Stage.CORRECTING
            val relaxed = RewriteEngine.hasSelfCorrection(spoken)
            streamJob = scope.launch {
                val tone = AppToneRepository(this@RewriteActivity).toneFor(category)
                // L3: at Medium/Full, show the model how THIS user likes their dictation cleaned,
                // using their closest past corrections as few-shot (skipped at Light to keep it cheap).
                val examples = if (s.polishLevel == PolishLevel.MEDIUM || s.polishLevel == PolishLevel.FULL)
                    withContext(Dispatchers.IO) {
                        fewShotBlock(CorrectionCorpus.similar(applicationContext, cleaned, category.key, k = 2))
                    } else ""
                // The cleanup level (light/medium/full) tunes how much the model may edit.
                val prompt = buildString {
                    append(Defaults.DICTATION_PROMPT)
                    if (s.polishLevel.instruction.isNotEmpty()) append("\n\n").append(s.polishLevel.instruction)
                    if (tone.isNotBlank()) append("\n\nTone for this app: ").append(tone)
                    if (examples.isNotEmpty()) append("\n\n").append(examples)
                }
                collectInto(
                    streamFor(s, prompt, cleaned),
                    { output += it },
                    { _ ->
                        // The polish is optional — never throw away a good transcript on its failure.
                        notice = "Couldn't polish. Using the cleaned text."
                        toReview(cleaned)
                    },
                    {
                        // Content-preservation guard: if the model dropped too much or ballooned
                        // with invented content, fall back to the deterministic text.
                        val polished = RewriteEngine.cleanOutput(output)
                        if (polished.isBlank() || !RewriteEngine.preservesContent(cleaned, polished, relaxed)) {
                            notice = "Polish changed too much. Using the cleaned text."
                            toReview(cleaned)
                        } else {
                            toReview(dropChatTerminalPeriod(polished, category))
                        }
                    },
                )
            }
        }

        /**
         * Transcribe a take and run it through the cleanup pipeline. Shared by the first
         * attempt and every retry — a retry must not be a second, subtly different code path.
         * [recId] names the durable copy; the cloud backend uploads that exact file.
         */
        fun runTranscription(
            s: Settings,
            samples: ShortArray,
            recId: String?,
            live: LiveTranscriber? = null,
            tail: ShortArray? = null,
        ) {
            error = null; notice = null; output = ""; finalText = ""
            recId?.let { PendingAudio.claim(it) }
            pendingId = recId
            stage = Stage.TRANSCRIBING
            streamJob = scope.launch {
                try {
                    val vocab = VocabRepository(this@RewriteActivity).get()
                    // Personal vocab biases decoding (B3) on both backends, then snaps
                    // remaining near-misses afterward (B2).
                    val bias = if (vocab.isEmpty()) null else VocabCorrector.biasPrompt(vocab)
                    val t0 = System.nanoTime()
                    val raw = if (s.sttProvider == "local") {
                        suspend fun whole() =
                            OnDeviceStt.transcribe(this@RewriteActivity, s, WavIo.toFloats(samples), bias)
                        // Most of the take was transcribed while it was spoken; only the tail is
                        // left. Any failure there costs time, not words: decode the whole take.
                        if (live != null && tail != null) {
                            try { live.finish(tail) } catch (e: Exception) {
                                if (e is kotlinx.coroutines.CancellationException) throw e
                                android.util.Log.w("RewriteActivity", "live transcription failed, decoding whole", e)
                                live.cancel()
                                whole()
                            }
                        } else whole()
                    } else {
                        SttEngine.transcribe(s, PendingAudio.wavFile(this@RewriteActivity, recId!!), bias)
                    }
                    android.util.Log.i(
                        "RewriteActivity",
                        "stt after stop=${(System.nanoTime() - t0) / 1_000_000}ms live=${live != null && tail != null}",
                    )
                    // On a transliterating model, protect the Hindi function words by name.
                    // Learned entries like "mean", "by", "home" and "honey" otherwise swallow
                    // main, mein, bhai, hoon and thik. Names still get corrected at any length,
                    // which a length floor could not manage.
                    val guardHindi = isTransliteratingModel(s)
                    val text = if (vocab.isEmpty()) raw else VocabCorrector.correct(raw, vocab, guardHindi)
                    if (text.isBlank()) { error = "Empty transcript. Try again."; stage = Stage.ERROR }
                    else process(s, text)
                } catch (e: Exception) {
                    // Deliberately does not touch the saved recording. This is exactly the
                    // failure the write-ahead copy exists for; deleting it here is what used
                    // to turn a transient error into permanently lost words.
                    error = friendlyError(e); stage = Stage.ERROR
                }
            }
        }

        /** Re-run the saved audio, optionally on a different engine. */
        fun retryTranscription(s: Settings) {
            val id = pendingId ?: return
            val samples = PendingAudio.samples(this@RewriteActivity, id)
            if (samples == null) {
                error = "That recording is no longer on this device."
                stage = Stage.ERROR
                return
            }
            runTranscription(s, samples, id)
        }

        fun stopRecording(s: Settings) {
            if (stage != Stage.RECORDING) return
            durationSec = ((System.currentTimeMillis() - recStartMs) / 1000L).toInt().coerceAtLeast(1)
            BubbleService.recordingStopper = null
            ampJob?.cancel()
            BubbleService.instance?.showIdle()
            val samples = audioRecorder.stop()
            // Pieces were cut and are decoding: hand the tail over. Otherwise (a short take, or
            // cutting was abandoned) the live transcriber has nothing to add; drop it.
            val tail = audioRecorder.tail
            // sttProvider re-checked for the same reason as in DictationController.stop(): a
            // mid-take switch to a cloud engine would otherwise strand the "live-stt" thread.
            val live = liveStt?.takeIf { tail != null && samples != null && s.sttProvider == "local" }
            if (live == null) liveStt?.cancel()
            liveStt = null
            if (samples == null) {
                error = "Didn't catch any audio. Tap and speak a little longer."
                stage = Stage.ERROR
                return
            }
            // Write-ahead: the take is on durable storage before the first transcription
            // attempt, on the on-device path too — that path used to hold the only copy in
            // RAM, so any failure or process death took the recording with it.
            val host = (dictationHostPkg ?: OpenWisprAccessibilityService.lastHostPackage).orEmpty()
            val rec = PendingAudio.begin(
                this@RewriteActivity, samples, durationSec,
                appPackage = host, appLabel = appLabel(host),
                sttProvider = s.sttProvider, sttModel = s.sttModel,
            )
            if (rec == null && s.sttProvider != "local") {
                // The cloud upload needs a file and we just failed to write one — say so
                // rather than proceeding as if a recoverable copy existed.
                error = "Couldn't save the recording. Free up some storage and try again."
                stage = Stage.ERROR
                return
            }
            runTranscription(s, samples, rec?.id, live, tail)
        }

        fun startRecording(s: Settings) {
            error = null; notice = null; transcript = ""; output = ""; finalText = ""; amps.clear()
            // "Keep history" off promises nothing is saved to disk. Clear anything a previous
            // session left behind (e.g. a crash mid-dictation) before this one writes its own.
            if (!DictationHistory.keepHistory(this@RewriteActivity)) {
                val ctx = applicationContext
                Thread { runCatching { PendingAudio.purgeAll(ctx) } }.start()
            }
            // A previous take in this sheet (they hit "Record again") is no longer live. It
            // keeps its audio and stays retryable from Home; this take gets its own row.
            pendingId?.let { PendingAudio.release(it) }
            pendingId = null
            // Snapshot the target app now, while it still has focus, before our sheet or any
            // system window can steal it (otherwise the entry gets mislabelled, e.g. "System UI").
            dictationHostPkg = OpenWisprAccessibilityService.lastHostPackage
            recStartMs = System.currentTimeMillis()
            // Hold-to-talk never uses VAD: the finger lifting is the end of the take, and an
            // auto-stop firing on a mid-sentence pause would cut the user off while they are
            // still visibly holding the button down.
            val useVad = s.vadAutoStop && !pushToTalk
            liveStt?.cancel()
            liveStt = if (LiveTranscriber.applies(this@RewriteActivity, s)) {
                LiveTranscriber(this@RewriteActivity, s) {
                    VocabRepository(this@RewriteActivity).get().let { v ->
                        if (v.isEmpty()) null else VocabCorrector.biasPrompt(v)
                    }
                }
            } else null
            audioRecorder.onPiece = liveStt?.let { l -> { piece: ShortArray -> l.submit(piece) } }
            try { audioRecorder.start(vadAutoStop = useVad, onAutoStop = { stopRecording(s) }) }
            catch (e: Exception) {
                liveStt?.cancel(); liveStt = null
                error = e.message ?: "Couldn't start the mic."; stage = Stage.ERROR; return
            }
            stage = Stage.RECORDING
            BubbleService.instance?.showRecording()
            BubbleService.recordingStopper = { stopRecording(s) }
            // The release can beat us here: launching this activity takes long enough that a
            // quick press-and-let-go finishes before the recorder exists. BubbleService clears
            // the flag on release, so an already-lifted finger means stop now, not never.
            if (pushToTalk && !BubbleService.holdingToTalk) { stopRecording(s); return }
            ampJob?.cancel()
            ampJob = scope.launch {
                while (isActive && audioRecorder.isRecording) {
                    val raw = audioRecorder.amplitude()
                    BubbleService.instance?.showAmplitude(raw)
                    amps.add(AudioRecorder.level(raw))
                    if (amps.size > 56) amps.removeAt(0)
                    delay(55)
                }
            }
        }

        fun requestMicThenRecord(s: Settings) {
            val granted = ContextCompat.checkSelfPermission(
                this, Manifest.permission.RECORD_AUDIO
            ) == PackageManager.PERMISSION_GRANTED
            if (granted) startRecording(s) else micPermission.launch(Manifest.permission.RECORD_AUDIO)
        }

        fun ensurePermissionThenRecord(s: Settings) {
            if (s.sttProvider == "local") {
                if (!OnDeviceStt.isReady(this, s.sttModel, s.sttLanguage)) {
                    // Onboarding starts the model download and deliberately doesn't wait for
                    // it, so a first dictation legitimately lands mid-download. Sit on a
                    // spinner and start the moment it lands; only a genuinely stalled or
                    // failed download should reach the error below. Nudge the download too,
                    // in case it hasn't started yet (e.g. this is a resumed process).
                    OnDeviceStt.parakeetBundle(s.sttModel, s.sttLanguage)?.ensureDownloading(this)
                    error = null
                    stage = Stage.WAITING_MODEL
                    scope.launch {
                        val deadline = System.currentTimeMillis() + MODEL_WAIT_TIMEOUT_MS
                        while (System.currentTimeMillis() < deadline) {
                            delay(500)
                            if (OnDeviceStt.isReady(this@RewriteActivity, s.sttModel, s.sttLanguage)) {
                                requestMicThenRecord(s)
                                return@launch
                            }
                        }
                        error = "On-device model not downloaded. Open Settings → Voice → Download model."
                        stage = Stage.ERROR
                    }
                    return
                }
            } else if (!s.isSttConfigured) {
                error = "No speech-to-text key set. Open OpenWispr settings."
                stage = Stage.ERROR
                return
            }
            requestMicThenRecord(s)
        }

        fun onMicTap() {
            val s = settings ?: return
            when (stage) {
                Stage.RECORDING -> stopRecording(s)
                Stage.IDLE, Stage.REVIEW, Stage.ERROR -> ensurePermissionThenRecord(s)
                else -> {}
            }
        }

        /**
         * [discardAudio] separates the two ways out of this sheet. "Discard" is the user
         * throwing the dictation away — a terminal outcome, so the recording goes with it.
         * Backing out of an error is not: that audio stays on disk, retryable from Home.
         */
        fun cancelAndFinish(discardAudio: Boolean = false) {
            streamJob?.cancel(); ampJob?.cancel()
            BubbleService.recordingStopper = null
            BubbleService.instance?.showIdle()
            audioRecorder.cancel()
            liveStt?.cancel(); liveStt = null
            pendingId?.let { id ->
                val ctx = applicationContext
                pendingId = null
                if (discardAudio) Thread { runCatching { PendingAudio.discard(ctx, id) } }.start()
                else PendingAudio.release(id)
            }
            setResult(Activity.RESULT_CANCELED)
            finish()
        }

        LaunchedEffect(Unit) {
            val s = repo.get(); settings = s
            val retry = retryId
            if (retry != null) {
                // Opened from Home to re-run a recording an earlier attempt never finished.
                val rec = withContext(Dispatchers.IO) { PendingAudio.get(this@RewriteActivity, retry) }
                val saved = withContext(Dispatchers.IO) { PendingAudio.samples(this@RewriteActivity, retry) }
                if (rec == null || saved == null) {
                    error = "That recording is no longer on this device."; stage = Stage.ERROR
                } else {
                    durationSec = rec.durationSec
                    dictationHostPkg = rec.appPackage.ifBlank { null }
                    runTranscription(s, saved, retry)
                }
            } else if (autoRecord) ensurePermissionThenRecord(s)
        }
        LaunchedEffect(pendingStart) {
            if (pendingStart) { pendingStart = false; settings?.let { startRecording(it) } }
        }
        // Auto-insert after the edit window unless the user is editing.
        LaunchedEffect(stage, editing) {
            if (stage == Stage.REVIEW && !editing && finalText.isNotBlank()) {
                val total = editWindowMs(finalText)
                var e = 0L; val step = 16L
                while (e < total && isActive) {
                    countdown = 1f - e.toFloat() / total
                    delay(step); e += step
                }
                if (isActive && stage == Stage.REVIEW && !editing) {
                    recordHistory(transcript, finalText, durationSec, edited = false,
                        onDevice = settings?.sttProvider == "local")
                    recordCorpus(finalText, finalText, edited = false)
                    acceptVoice(finalText)
                }
            }
        }
        LaunchedEffect(editing) { if (editing) runCatching { editFocus.requestFocus() } }
        // Gentle cue when the result is ready to review (before it auto-inserts).
        LaunchedEffect(stage) {
            if (stage == Stage.REVIEW) runCatching { haptics.performHapticFeedback(HapticFeedbackType.LongPress) }
        }
        DisposableEffect(Unit) {
            onDispose {
                BubbleService.recordingStopper = null
                ampJob?.cancel()
                BubbleService.instance?.showIdle()
            }
        }

        // On the direct-insert path the bubble *is* the UI. Recording already turns it into a
        // waveform; this carries it through transcribe and polish, which is otherwise a silent
        // gap with nothing on screen at all.
        LaunchedEffect(stage) {
            if (chromeless && (stage == Stage.TRANSCRIBING || stage == Stage.CORRECTING)) {
                BubbleService.instance?.showWorking()
            }
        }

        // No sheet: listening and working live on the bubble, and the text lands in the field.
        // An error still needs somewhere to be said, so it brings the sheet back rather than
        // failing invisibly. Everything above this point is effects and runs either way; the
        // sheet body below is pure UI, which is what makes returning here safe.
        if (chromeless && stage != Stage.ERROR) return

        BottomSheet(onScrimTap = { if (stage == Stage.RECORDING) onMicTap() else cancelAndFinish() }) {
            SheetHeader(
                when (stage) {
                    Stage.WAITING_MODEL -> "Finishing setup"
                    Stage.RECORDING -> "Listening"
                    Stage.TRANSCRIBING -> "Transcribing"
                    Stage.CORRECTING -> "Polishing"
                    Stage.REVIEW -> "Ready"
                    else -> "OpenWispr"
                }
            )

            when (stage) {
                Stage.WAITING_MODEL -> {
                    val waitingBundle = settings?.let { OnDeviceStt.parakeetBundle(it.sttModel, it.sttLanguage) }
                    val showPct = waitingBundle != null
                    val parakeetDlPct = when (waitingBundle) {
                        ParakeetModelManager.MULTILINGUAL -> parakeetMlPct
                        else -> parakeetEnPct
                    }
                    TranscribingRing("Finishing setup")
                    Text(
                        if (showPct) "Your speech model is still downloading (${(parakeetDlPct * 100).toInt()}%). I'll start listening the moment it's ready."
                        else "Your speech model is still downloading. I'll start listening the moment it's ready.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    if (showPct) {
                        Spacer(Modifier.height(4.dp))
                        LinearProgressIndicator(
                            progress = { parakeetDlPct.coerceIn(0f, 1f) },
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                        TextButton(onClick = { cancelAndFinish() }) { Text("Cancel") }
                    }
                }

                Stage.RECORDING -> {
                    ListeningOrb(amps, Modifier.fillMaxWidth().height(132.dp))
                    // Only promise an auto-stop when one can actually happen. The old copy said
                    // "I'll stop when you pause" unconditionally, including when auto-stop was
                    // switched off or the VAD model had failed to load, so the recording just
                    // ran on and looked broken.
                    Text(
                        when {
                            pushToTalk -> "Keep holding and speak. Release to send."
                            audioRecorder.vadActive -> "Speak now. I'll stop when you pause."
                            else -> "Speak now. Tap Done when you're finished."
                        },
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                        TextButton(onClick = { cancelAndFinish() }) { Text("Cancel") }
                        TextButton(onClick = { onMicTap() }) {
                            Icon(Icons.Default.Check, null, Modifier.size(18.dp)); Text("  Done")
                        }
                    }
                }

                Stage.TRANSCRIBING -> TranscribingRing("Transcribing")

                Stage.CORRECTING -> {
                    TranscribingRing("Polishing")
                    if (output.isNotBlank()) {
                        OutputText(RewriteEngine.cleanOutput(output))
                    }
                }

                Stage.REVIEW -> {
                    if (editing) {
                        OutlinedTextField(
                            value = editText,
                            onValueChange = { editText = it },
                            modifier = Modifier.fillMaxWidth().focusRequester(editFocus),
                        )
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                            TextButton(onClick = {
                                runCatching { haptics.performHapticFeedback(HapticFeedbackType.LongPress) }
                                cancelAndFinish(discardAudio = true)
                            }) {
                                Icon(Icons.Default.Close, null, Modifier.size(18.dp)); Text("  Discard")
                            }
                            TextButton(onClick = {
                                runCatching { haptics.performHapticFeedback(HapticFeedbackType.LongPress) }
                                learnFromEditAsync(finalText, editText)
                                recordHistory(transcript, editText, durationSec, edited = true,
                                    onDevice = settings?.sttProvider == "local")
                                recordCorpus(finalText, editText, edited = true)
                                acceptVoice(editText)
                            }) {
                                Icon(Icons.Default.Check, null, Modifier.size(18.dp)); Text("  Insert")
                            }
                        }
                    } else {
                        notice?.let {
                            Text(it, style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        OutputText(finalText)
                        LinearProgressIndicator(
                            progress = { countdown },
                            modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(3.dp)),
                        )
                        Row(
                            Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            TextButton(onClick = {
                                runCatching { haptics.performHapticFeedback(HapticFeedbackType.LongPress) }
                                editing = true
                            }) {
                                Icon(Icons.Default.Edit, null, Modifier.size(18.dp)); Text("  Edit")
                            }
                            Row {
                                TextButton(onClick = {
                                    runCatching { haptics.performHapticFeedback(HapticFeedbackType.LongPress) }
                                    cancelAndFinish(discardAudio = true)
                                }) { Text("Discard") }
                                TextButton(onClick = {
                                    runCatching { haptics.performHapticFeedback(HapticFeedbackType.LongPress) }
                                    recordHistory(transcript, finalText, durationSec, edited = false,
                                        onDevice = settings?.sttProvider == "local")
                                    recordCorpus(finalText, finalText, edited = false)
                                    acceptVoice(finalText)
                                }) {
                                    Icon(Icons.Default.Check, null, Modifier.size(18.dp)); Text("  Insert")
                                }
                            }
                        }
                    }
                }

                Stage.IDLE, Stage.ERROR -> {
                    if (error != null) {
                        Text(error!!, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodyMedium)
                    }
                    // The recording outlived the failure, so offer to re-run it before asking
                    // the user to say the whole thing again. Two choices only — re-run the
                    // audio we still have, or start over. Back dismisses; the recording stays
                    // on disk either way and is retryable from Home.
                    val saved = pendingId
                    // Re-running the *same* on-device engine on the *same* samples is
                    // deterministic — it fails identically. So a retry prefers the other
                    // downloaded engine, which is the only thing that can actually rescue the
                    // take. Falls back to the current engine (cloud, or only one model), where
                    // a retry does mean something because the failure was transient.
                    val alt = if (saved != null) settings?.let { altOnDeviceEngine(it) } else null
                    if (saved != null) {
                        Text(
                            if (alt != null)
                                "Your recording is saved on this device. Nothing was lost. " +
                                    "Retry runs it again on ${alt.second}."
                            else "Your recording is saved on this device. Nothing was lost.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                        if (saved != null) {
                            TextButton(onClick = {
                                settings?.let { s ->
                                    retryTranscription(if (alt != null) s.copy(sttModel = alt.first) else s)
                                }
                            }) {
                                Icon(Icons.Default.Refresh, null, Modifier.size(18.dp)); Text("  Retry")
                            }
                        }
                        TextButton(onClick = { onMicTap() }) {
                            Icon(Icons.Default.Mic, null, Modifier.size(18.dp))
                            Text(if (saved != null) "  Record again" else "  Try again")
                        }
                    }
                }
            }
        }
    }

    /** Collect a streaming Flow<String>, forwarding chunks/errors/completion. */
    private suspend fun collectInto(
        flow: kotlinx.coroutines.flow.Flow<String>,
        onChunk: (String) -> Unit,
        onError: (Throwable) -> Unit,
        onDone: () -> Unit,
    ) {
        var failed = false
        flow.catch { e -> failed = true; onError(e) }
            .onCompletion { cause -> if (cause == null && !failed) onDone() }
            .collect { chunk -> onChunk(chunk) }
    }

    // ---------------- chip rewrite sheet (text selected via PROCESS_TEXT) ----------------

    @Composable
    private fun ChipRewriteSheet(title: String, acceptLabel: String, onAccept: (String) -> Unit) {
        val scope = rememberCoroutineScope()
        val haptics = LocalHapticFeedback.current
        var selectedAction by remember { mutableStateOf<String?>(null) }
        var output by remember { mutableStateOf("") }
        var streaming by remember { mutableStateOf(false) }
        var done by remember { mutableStateOf(false) }
        var error by remember { mutableStateOf<String?>(null) }
        var streamJob by remember { mutableStateOf<Job?>(null) }

        fun run(actionId: String) {
            runCatching { haptics.performHapticFeedback(HapticFeedbackType.LongPress) }
            streamJob?.cancel()
            selectedAction = actionId; output = ""; error = null; done = false; streaming = true
            streamJob = scope.launch {
                // Anti-AI guardrails humanize prose; they fight structured output, so
                // turn them off for Prompt Engineer (which needs its bold template).
                val settings = repo.get().let {
                    if (actionId == "prompt_engineer") it.copy(antiAI = false) else it
                }
                if (!llmReady(settings)) {
                    error = if (settings.provider == "local")
                        "On-device model not downloaded. Open OpenWispr → Save settings."
                    else "No API key set. Open OpenWispr to configure it."
                    streaming = false
                    return@launch
                }
                if (sourceState.value.isBlank()) {
                    error = "Nothing to transform. Copy some text first."
                    streaming = false
                    return@launch
                }
                streamFor(settings, Defaults.DEFAULT_PROMPTS.getValue(actionId), sourceState.value)
                    .catch { e -> error = friendlyError(e); streaming = false }
                    .onCompletion { cause ->
                        if (cause == null && error == null) { output = RewriteEngine.cleanOutput(output); done = true }
                        streaming = false
                    }
                    .collect { chunk -> output += chunk }
            }
        }

        BottomSheet(onScrimTap = {
            streamJob?.cancel(); setResult(Activity.RESULT_CANCELED); finish()
        }) {
            SheetHeader(title)
            ChipRow(enabled = !streaming, selected = selectedAction, onPick = ::run)

            when {
                error != null -> Text(error!!, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodyMedium)
                selectedAction == null -> Text(
                    sourceState.value.ifEmpty { "Reading clipboard…" },
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.fillMaxWidth().heightIn(max = 160.dp).verticalScroll(rememberScrollState()),
                )
                streaming && output.isBlank() -> TranscribingRing("Working")
                else -> OutputText(RewriteEngine.cleanOutput(output).ifEmpty { "…" })
            }

            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End, verticalAlignment = Alignment.CenterVertically) {
                if (streaming) CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
                if (selectedAction != null && !streaming && error == null) {
                    TextButton(onClick = { run(selectedAction!!) }) {
                        Icon(Icons.Default.Refresh, null, Modifier.size(18.dp)); Text("  Redo")
                    }
                }
                TextButton(onClick = { streamJob?.cancel(); setResult(Activity.RESULT_CANCELED); finish() }) {
                    Icon(Icons.Default.Close, null, Modifier.size(18.dp)); Text("  Discard")
                }
                TextButton(enabled = done && output.isNotBlank(), onClick = { onAccept(output) }) {
                    Icon(Icons.Default.Check, null, Modifier.size(18.dp)); Text("  $acceptLabel")
                }
            }
        }
    }

    // ---------------- shared UI pieces ----------------

    @Composable
    private fun BottomSheet(onScrimTap: () -> Unit, content: @Composable ColumnScope.() -> Unit) {
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.BottomCenter) {
            // Tap above the sheet to dismiss/stop.
            Spacer(Modifier.fillMaxSize().clickable(onClick = onScrimTap))
            Surface(
                modifier = Modifier.fillMaxWidth().navigationBarsPadding().imePadding(),
                color = MaterialTheme.colorScheme.surface,
                shape = RoundedCornerShape(topStart = 26.dp, topEnd = 26.dp),
                tonalElevation = 8.dp,
                shadowElevation = 16.dp,
            ) {
                Column(
                    modifier = Modifier.fillMaxWidth().padding(20.dp),
                    verticalArrangement = Arrangement.spacedBy(14.dp),
                    content = content,
                )
            }
        }
    }

    @Composable
    private fun SheetHeader(title: String) {
        // Mono uppercase "eyebrow" caption (handoff label spec).
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            Box(Modifier.size(10.dp).clip(CircleShape).background(SunsetBrush))
            Text(
                title.uppercase(),
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }

    @Composable
    private fun OutputText(text: String) {
        Column(Modifier.fillMaxWidth().heightIn(max = 260.dp).verticalScroll(rememberScrollState())) {
            Text(text, style = MaterialTheme.typography.bodyLarge)
        }
    }

    @OptIn(ExperimentalLayoutApi::class)
    @Composable
    private fun ChipRow(enabled: Boolean, selected: String?, onPick: (String) -> Unit) {
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            for (action in Defaults.ACTIONS) {
                AssistChip(
                    onClick = { if (enabled) onPick(action.id) },
                    enabled = enabled || selected == action.id,
                    label = { Text(action.title) },
                )
            }
        }
    }

    /** Transcribing/Polishing: a rotating sunset ring around the cream Aperture mark. */
    @Composable
    private fun TranscribingRing(label: String) {
        val t = rememberInfiniteTransition(label = "ring")
        val angle by t.animateFloat(
            initialValue = 0f, targetValue = 360f,
            animationSpec = infiniteRepeatable(tween(1100, easing = LinearEasing)),
            label = "spin",
        )
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(14.dp)) {
            Box(Modifier.size(48.dp), contentAlignment = Alignment.Center) {
                Canvas(Modifier.fillMaxSize()) {
                    rotate(angle) {
                        val w = 4.dp.toPx()
                        drawArc(
                            brush = Brush.sweepGradient(
                                listOf(BrandAmber.copy(alpha = 0f), BrandAmber, BrandCoral, BrandRose),
                            ),
                            startAngle = 0f,
                            sweepAngle = 300f,
                            useCenter = false,
                            topLeft = Offset(w / 2f, w / 2f),
                            size = Size(size.width - w, size.height - w),
                            style = Stroke(width = w, cap = StrokeCap.Round),
                        )
                    }
                }
                Icon(
                    painter = painterResource(R.drawable.ic_aperture),
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(22.dp),
                )
            }
            Text(
                label.uppercase(),
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }

    /** Listening: a sunset-gradient disc with live equalizer bars and outward ripple rings. */
    @Composable
    private fun ListeningOrb(amps: List<Float>, modifier: Modifier = Modifier) {
        val t = rememberInfiniteTransition(label = "orb")
        val ripple by t.animateFloat(
            initialValue = 0f, targetValue = 1f,
            animationSpec = infiniteRepeatable(tween(1800, easing = LinearEasing)),
            label = "ripple",
        )
        val level = amps.takeLast(8).maxOrNull() ?: 0f
        Box(modifier, contentAlignment = Alignment.Center) {
            Canvas(Modifier.fillMaxSize()) {
                val center = Offset(size.width / 2f, size.height / 2f)
                val baseR = size.minDimension * 0.30f

                // Outward ripples — "the breath becomes a sound."
                for (k in 0..1) {
                    val p = (ripple + k * 0.5f) % 1f
                    val r = baseR * (1f + p * 1.7f)
                    drawCircle(
                        color = BrandCoral.copy(alpha = (1f - p) * 0.35f),
                        radius = r,
                        center = center,
                        style = Stroke(width = 2.dp.toPx()),
                    )
                }

                // Gradient disc, gently breathing with the live level.
                val discR = baseR * (1f + level * 0.12f)
                drawCircle(brush = SunsetBrush, radius = discR, center = center)

                // Cream equalizer bars over the disc.
                val bars = amps.takeLast(9)
                if (bars.isNotEmpty()) {
                    val span = discR * 1.25f
                    val slot = (span * 2f) / bars.size
                    val barW = (slot * 0.5f).coerceAtLeast(2f)
                    bars.forEachIndexed { i, a ->
                        val h = (a * discR * 1.6f).coerceIn(barW, discR * 1.7f)
                        val x = center.x - span + i * slot + slot / 2f
                        drawRoundRect(
                            color = MarkCream,
                            topLeft = Offset(x - barW / 2f, center.y - h / 2f),
                            size = Size(barW, h),
                            cornerRadius = CornerRadius(barW / 2f, barW / 2f),
                        )
                    }
                }
            }
        }
    }
}
