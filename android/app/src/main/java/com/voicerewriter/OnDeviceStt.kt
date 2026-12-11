package com.voicerewriter

import android.content.Context

/**
 * Routes on-device transcription to the right local engine based on the selected [Settings.sttModel]:
 * a Parakeet transducer bundle (sherpa-onnx) for `"parakeet"` / `"parakeet_ultra"`, otherwise
 * whisper.cpp (tiny/base/small). Keeps call sites (RewriteActivity, EvalService, BubbleService)
 * engine-agnostic.
 */
object OnDeviceStt {

    fun isParakeet(modelId: String): Boolean = ParakeetModelManager.spec(modelId) != null

    /**
     * Resolve a stored [Settings.sttModel] to a concrete on-device model id. A blank or
     * unrecognized value (e.g. a fresh install, where the field is empty) falls back to the
     * local provider's default — Parakeet — so the recommended engine is used by default.
     *
     * [language] is the dictation language, and it decides *which* Parakeet bundle runs:
     *
     *  - the selected bundle wins when it can hear that language (v2 is English-only, Ultra has
     *    25 European languages);
     *  - otherwise Ultra takes over, because it is the multilingual one and a documented upgrade
     *    over whisper for those languages (Italian FLEURS WER 2.2% vs 3.2% for v3);
     *  - only if the language is outside all 25 (Hindi, Arabic, Chinese, …) does Whisper run. No
     *    amount of settings gives a 25-language transducer Hindi, and a silent English-shaped
     *    answer to Devanagari speech is worse than a slower correct one.
     *
     * This is the one place that decision lives, so every call site (dictation, warm-up,
     * readiness, Settings' model list) agrees.
     */
    @JvmOverloads
    fun resolveModel(modelId: String, language: String = DictationLanguage.DEFAULT): String {
        val known = isParakeet(modelId) || WhisperModelManager.MODELS.any { it.id == modelId }
        val id = if (known) modelId else Defaults.STT_PROVIDERS.getValue("local").defaultModel
        val spec = ParakeetModelManager.spec(id) ?: return id // Whisper: left alone in any language
        if (spec.supports(language)) return id
        val ultra = ParakeetModelManager.spec(ParakeetModelManager.ULTRA_MODEL_ID)
        if (ultra != null && ultra.supports(language)) return ultra.id
        return WhisperModelManager.DEFAULT_MODEL
    }

    /**
     * Same as [resolveModel] but able to see what is actually on disk, so a Hindi user who has
     * `small` downloaded gets `small` rather than the registry default. Falls back to the
     * default when nothing better is present — the caller still has to handle "not downloaded".
     */
    fun resolveModel(context: Context, modelId: String, language: String): String {
        val id = resolveModel(modelId, language)
        if (isParakeet(id)) return id
        // Biggest-first: GENERIC is ordered tiny -> small, and accuracy tracks size. It excludes
        // the transliterating fine-tunes on purpose: the Hinglish model emits Roman script, so
        // handing it a Tamil or Marathi dictation would produce confident nonsense.
        return WhisperModelManager.GENERIC.lastOrNull { WhisperModelManager.isReady(context, it.id) }?.id ?: id
    }

    /**
     * Is the engine this user would actually transcribe with downloaded? [language] matters:
     * a Hindi user with Parakeet selected is really waiting on a Whisper model, and answering
     * about Parakeet would send them into a dictation that cannot run.
     */
    @JvmOverloads
    fun isReady(context: Context, modelId: String, language: String = DictationLanguage.DEFAULT): Boolean =
        resolveModel(context, modelId, language).let { isDownloaded(context, it) }

    /**
     * Is *this exact* model downloaded, ignoring which one the language would route to. Settings
     * needs this to badge each row with its own state instead of the state of the model that
     * would run.
     */
    fun isDownloaded(context: Context, modelId: String): Boolean = when {
        ParakeetModelManager.spec(modelId) != null -> ParakeetModelManager.isReady(context, modelId)
        WhisperModelManager.MODELS.any { it.id == modelId } -> WhisperModelManager.isReady(context, modelId)
        else -> false
    }

    suspend fun transcribe(context: Context, settings: Settings, samples: FloatArray, biasPrompt: String? = null): String {
        val id = resolveModel(context, settings.sttModel, settings.sttLanguage)
        val s = if (id != settings.sttModel) settings.copy(sttModel = id) else settings
        return if (isParakeet(id)) LocalParakeetStt.transcribe(context, s, samples, biasPrompt)
        else LocalWhisperStt.transcribe(context, s, samples, biasPrompt)
    }

    @JvmOverloads
    suspend fun warm(
        context: Context,
        modelId: String,
        biasPrompt: String? = null,
        language: String = DictationLanguage.DEFAULT,
    ) = resolveModel(context, modelId, language).let { id ->
        if (isParakeet(id)) LocalParakeetStt.warm(context, id, biasPrompt)
        else LocalWhisperStt.warm(context, id)
    }
}
