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
     *  - **Anything else** (Hindi, Arabic, Japanese, Chinese, ...) -> Whisper, whose ggml builds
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
        val known = isParakeet(modelId) || WhisperModelManager.MODELS.any { it.id == modelId }
        val id = if (known) modelId else Defaults.STT_PROVIDERS.getValue("local").defaultModel
        // An explicit Whisper choice is left alone: whisper.cpp handles every language itself.
        if (!isParakeet(id)) return id
        return ParakeetModelManager.forLanguage(language)?.modelId ?: WhisperModelManager.DEFAULT_MODEL
    }

    /**
     * Same as [resolveModel] but able to see what is actually on disk, so a Hindi user who has
     * `small` downloaded gets `small` rather than the registry default. Falls back to the
     * default when nothing better is present — the caller still has to handle "not downloaded".
     */
    fun resolveModel(context: Context, modelId: String, language: String): String {
        val id = resolveModel(modelId, language)
        // A bundle the language prefers is only better if it is on this device. A user who
        // downloaded and picked the multilingual bundle and left the dictation language on
        // English would otherwise be sent to v2, which they never installed: the dictation
        // ends in "model not downloaded" while Settings shows a downloaded, Active model.
        // The bundle they picked wins when it can hear the language and it is what is here.
        if (isParakeet(id) && !isDownloaded(context, id)) {
            ParakeetModelManager.forId(modelId)
                ?.takeIf { it.supports(language) && it.isReady(context) }
                ?.let { return it.modelId }
        }
        // A Parakeet bundle is already the right answer for this language; only the Whisper
        // fallback has sizes to choose between.
        if (isParakeet(id)) return id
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
            ParakeetModelManager.forId(id)?.isReady(context) ?: WhisperModelManager.isReady(context, id)
        }

    /**
     * Is *this exact* model downloaded, ignoring which one the language would route to.
     * Settings badges each row with its own state; [isReady] would answer about the model that
     * would run instead, so the English row would claim to be downloaded when only the
     * multilingual bundle is on disk.
     */
    fun isDownloaded(context: Context, modelId: String): Boolean =
        ParakeetModelManager.forId(modelId)?.let { it.isReady(context) }
            ?: (WhisperModelManager.MODELS.any { it.id == modelId } &&
                WhisperModelManager.isReady(context, modelId))

    /**
     * The Parakeet bundle this user's settings would actually run, or null if they resolve to
     * Whisper. Screens that show download progress need the bundle rather than the id.
     */
    @JvmOverloads
    fun parakeetBundle(modelId: String, language: String = DictationLanguage.DEFAULT): ParakeetBundle? =
        ParakeetModelManager.forId(resolveModel(modelId, language))

    suspend fun transcribe(context: Context, settings: Settings, samples: FloatArray, biasPrompt: String? = null): String {
        val id = resolveModel(context, settings.sttModel, settings.sttLanguage)
        val s = if (id != settings.sttModel) settings.copy(sttModel = id) else settings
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
        val bundle = ParakeetModelManager.forId(id)
        if (bundle != null) LocalParakeetStt.warm(context, biasPrompt, bundle)
        else LocalWhisperStt.warm(context, id)
    }
}
