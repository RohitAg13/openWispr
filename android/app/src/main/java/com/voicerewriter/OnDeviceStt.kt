package com.voicerewriter

import android.content.Context

/**
 * Routes on-device transcription to the right local engine based on the selected
 * [Settings.sttModel] and [Settings.sttLanguage]: a Parakeet transducer bundle via sherpa-onnx,
 * otherwise whisper.cpp (tiny/base/small). Keeps call sites (RewriteActivity, DictationController,
 * EvalService, BubbleService) engine-agnostic.
 */
object OnDeviceStt {

    fun isParakeet(modelId: String): Boolean = ParakeetModelManager.forId(modelId) != null

    fun isTinyAsr(modelId: String): Boolean = TinyAsrModelManager.forId(modelId) != null

    /**
     * Resolve a stored [Settings.sttModel] to a concrete on-device model id. A blank or
     * unrecognized value (e.g. a fresh install, where the field is empty) falls back to the
     * local provider's default — Parakeet — so the recommended engine is used by default.
     *
     * [language] is the dictation language, and when Parakeet is selected it, not the stored
     * model id, decides which engine actually runs. There are three outcomes:
     *
     *  - **English** -> [ParakeetModelManager.ENGLISH] (v2). English-only, and the best English
     *    we can run on-device — better than v3, which is why v3 did not simply replace it.
     *  - **One of v3's other 24 languages** -> [ParakeetModelManager.MULTILINGUAL] (v3). This is
     *    new: these languages used to fall all the way back to Whisper, which is markedly worse
     *    on them than v3 is.
     *  - **A language tinyasr is the default for** (Hindi, Marathi, Urdu) ->
     *    [TinyAsrModelManager]. These used to fall all the way back to Whisper, which is the
     *    worst option we have on them; see [TinyAsrModelManager.DEFAULT_LANGUAGES] for the
     *    numbers. An explicit Whisper choice still wins over this — it is a default, not a
     *    seizure.
     *  - **Anything else** (Arabic, Japanese, Chinese, ...) -> Whisper, whose ggml builds
     *    are multilingual. No amount of settings will give a Parakeet bundle a language it was
     *    never trained on, and silently decoding Hindi with a European-language transducer would
     *    produce confident nonsense.
     *
     * Language wins over the stored model id on purpose: it is the explicit statement of what
     * the user is about to speak, so a user who picked "Parakeet" and then chose German gets the
     * multilingual bundle without having to understand that there are two.
     *
     * Where this falls through to Whisper, Whisper's largest downloaded size is preferred,
     * because Whisper's non-English accuracy falls off much faster than its English does —
     * `tiny` in Hindi is not worth shipping if `small` is already on disk.
     *
     * This is the one place that decision lives, so every call site (dictation, warm-up,
     * readiness, download) agrees.
     */
    @JvmOverloads
    fun resolveModel(modelId: String, language: String = DictationLanguage.DEFAULT): String {
        val known = isParakeet(modelId) || isTinyAsr(modelId) ||
            WhisperModelManager.MODELS.any { it.id == modelId }
        val id = if (known) modelId else Defaults.STT_PROVIDERS.getValue("local").defaultModel
        // tinyasr packs are multi-language and there is no pack for every dictation language,
        // so language picks the pack; a language no pack covers falls through to the Parakeet/
        // Whisper routing below rather than decoding with a transducer that never saw it.
        if (isTinyAsr(id)) {
            TinyAsrModelManager.forLanguage(language)?.let { return it.modelId }
            return ParakeetModelManager.forLanguage(language)?.modelId ?: WhisperModelManager.DEFAULT_MODEL
        }
        // An explicit Whisper choice is left alone: whisper.cpp handles every language itself,
        // and someone who picked a Whisper size for Hindi chose it. Only the *default* moves.
        if (!isParakeet(id)) return id
        // Parakeet cannot serve Hindi/Marathi/Urdu at all, so the question here is only what
        // the fallback should be. tinyasr beats Whisper on them by a wide margin at a quarter
        // of the download, so it is the fallback now.
        TinyAsrModelManager.defaultFor(language)?.let { return it.modelId }
        return ParakeetModelManager.forLanguage(language)?.modelId ?: WhisperModelManager.DEFAULT_MODEL
    }

    /**
     * Same as [resolveModel] but able to see what is actually on disk, so a Hindi user who has
     * `small` downloaded gets `small` rather than the registry default. Falls back to the
     * default when nothing better is present — the caller still has to handle "not downloaded".
     */
    fun resolveModel(context: Context, modelId: String, language: String): String {
        val id = resolveModel(modelId, language)
        // A Parakeet bundle or tinyasr pack is already the right answer for this language;
        // only the Whisper fallback has sizes to choose between.
        if (isParakeet(id) || isTinyAsr(id)) return id
        if (WhisperModelManager.MODELS.any { it.id == modelId }) return id
        // Biggest-first: GENERIC is ordered tiny -> small, and accuracy tracks size. It excludes
        // the transliterating fine-tunes on purpose: the Hinglish model emits Roman script, so
        // handing it a Tamil or Marathi dictation would produce confident nonsense.
        return WhisperModelManager.GENERIC.lastOrNull { WhisperModelManager.isReady(context, it.id) }?.id ?: id
    }

    /**
     * Is the engine this user would actually transcribe with downloaded? [language] matters:
     * a Hindi user with Parakeet selected is really waiting on a Whisper model, and a German one
     * is waiting on the multilingual bundle rather than the English one — answering about the
     * wrong engine would send them into a dictation that cannot run.
     */
    @JvmOverloads
    fun isReady(context: Context, modelId: String, language: String = DictationLanguage.DEFAULT): Boolean =
        resolveModel(context, modelId, language).let { id ->
            TinyAsrModelManager.forId(id)?.isReady(context)
                ?: ParakeetModelManager.forId(id)?.isReady(context)
                ?: WhisperModelManager.isReady(context, id)
        }

    /**
     * Is *this exact* model on disk, ignoring language routing.
     *
     * Distinct from [isReady], which answers "can this user dictate right now" and therefore
     * resolves the stored id through the language first. The Settings list needs the literal
     * question instead: with Hindi selected, `resolveModel("tinyasr-hi", ...)` is the Hindi
     * pack but `resolveModel("tinyasr-en", ...)` is *also* the Hindi pack, so asking the
     * routed question would have drawn both rows with the same download state and offered to
     * delete whichever one the router preferred.
     */
    fun isDownloaded(context: Context, modelId: String): Boolean =
        TinyAsrModelManager.forId(modelId)?.isReady(context)
            ?: ParakeetModelManager.forId(modelId)?.isReady(context)
            ?: WhisperModelManager.isReady(context, modelId)

    /**
     * The Parakeet bundle this user's settings would actually run, or null if they resolve to
     * Whisper. Screens that show download progress need the bundle rather than the id.
     */
    @JvmOverloads
    fun parakeetBundle(modelId: String, language: String = DictationLanguage.DEFAULT): ParakeetBundle? =
        ParakeetModelManager.forId(resolveModel(modelId, language))

    /**
     * Start downloading whichever engine this user's settings resolve to, if it isn't here yet.
     * Idempotent, and safe to call on every dictation attempt.
     *
     * The dictation paths call this when [isReady] says no, then sit on a spinner until it
     * lands. They used to ask [parakeetBundle] directly, which returns null for every
     * non-Parakeet engine — so once a language could resolve to tinyasr, "not downloaded" meant
     * a spinner that waited out its timeout and then told the user to go to Settings, with no
     * download ever started. Routing by engine rather than by Parakeet-or-nothing is the point
     * of this function existing.
     *
     * Whisper is deliberately not started here. Its resolved id is a registry default rather
     * than something the user chose, and silently pulling 488MB is worse than the error.
     */
    fun ensureEngineDownloading(context: Context, modelId: String, language: String) {
        val id = resolveModel(modelId, language)
        TinyAsrModelManager.forId(id)?.ensureDownloading(context)
            ?: ParakeetModelManager.forId(id)?.ensureDownloading(context)
    }

    suspend fun transcribe(context: Context, settings: Settings, samples: FloatArray, biasPrompt: String? = null): String {
        val id = resolveModel(context, settings.sttModel, settings.sttLanguage)
        val s = if (id != settings.sttModel) settings.copy(sttModel = id) else settings
        TinyAsrModelManager.forId(id)?.let { pack ->
            return LocalTinyAsrStt.transcribe(context, s, samples, biasPrompt, pack)
        }
        val bundle = ParakeetModelManager.forId(id)
        return if (bundle != null) LocalParakeetStt.transcribe(context, s, samples, biasPrompt, bundle)
        else LocalWhisperStt.transcribe(context, s, samples, biasPrompt)
    }

    @JvmOverloads
    suspend fun warm(
        context: Context,
        modelId: String,
        biasPrompt: String? = null,
        language: String = DictationLanguage.DEFAULT,
    ) = resolveModel(context, modelId, language).let { id ->
        val pack = TinyAsrModelManager.forId(id)
        val bundle = ParakeetModelManager.forId(id)
        if (pack != null) LocalTinyAsrStt.warm(context, pack)
        else if (bundle != null) LocalParakeetStt.warm(context, biasPrompt, bundle)
        else LocalWhisperStt.warm(context, id)
    }
}
