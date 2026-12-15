package com.voicerewriter

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.doublePreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map

/**
 * How hard the LLM polish edits, replacing the old on/off toggle. A graded
 * cleanup level — the `instruction` is appended to the dictation polish prompt. OFF skips
 * the model entirely (deterministic-only). The fine-tune ignores the level (it runs its
 * trained behavior); levels steer the cloud / generic on-device models.
 */
enum class PolishLevel(val key: String, val label: String, val blurb: String, val instruction: String) {
    OFF("off", "Off", "Deterministic cleanup only, no model. Fast and safe.", ""),
    LIGHT("light", "Light", "Model fixes only capitalization, spacing and punctuation.",
        "Only fix capitalization, spacing and punctuation. Keep all words the same."),
    MEDIUM("medium", "Medium", "Also splits run-on sentences and fixes small grammar.",
        "You may split run-on sentences and fix small grammar mistakes. " +
            "If the speaker corrects a previous word or number, keep only the corrected version."),
    FULL("full", "Full", "Fuller cleanup, with one small rewrite for clarity if needed.",
        "You may split run-on sentences and fix grammar, and use one small rewrite only if " +
            "needed for clarity. If the speaker corrects a previous word or number, keep only " +
            "the corrected version.");

    companion object {
        fun from(key: String?): PolishLevel = entries.firstOrNull { it.key == key } ?: FULL
    }
}

/** The app's default settings. */
data class Settings(
    val provider: String = Defaults.DEFAULT_PROVIDER,
    val model: String = Defaults.DEFAULT_MODEL,
    val customEndpoint: String = "",
    val apiKey: String = "",
    val voice: String = "",
    val antiAI: Boolean = true,
    val temperature: Double = Defaults.DEFAULT_TEMPERATURE,
    // --- Speech-to-text (Whisper) ---
    val sttProvider: String = Defaults.DEFAULT_STT_PROVIDER,
    val sttEndpoint: String = "", // only used when sttProvider == "custom"
    val sttKey: String = "",
    val sttModel: String = "",
    // The language you speak while dictating, and the thing that decides which on-device
    // engine runs: English uses the English-only Parakeet bundle, 24 more European languages
    // use the multilingual one, and everything else falls back to whisper.cpp. See
    // [OnDeviceStt.resolveModel], which owns that decision.
    val sttLanguage: String = DictationLanguage.deviceDefault(),
    // --- Dictation / rewrite behavior ---
    val defaultMode: String = Defaults.MODE_DICTATE, // "dictate" | "rewrite"
    val deterministicCleanup: Boolean = true, // fast rule-based cleanup (fillers, spoken forms, numbers, self-corrections)
    /**
     * Sentence-case the result. Off means the text is left in whatever case the recognizer
     * produced, which for Whisper is mostly lowercase with names and places capitalized —
     * requested by a user who writes that way deliberately. Only [TextProcessor]'s
     * capitalization stage is affected; filler removal, numbers and self-corrections still run.
     */
    val autoCapitalize: Boolean = true,
    val polishLevel: PolishLevel = PolishLevel.FULL, // LLM polish intensity (replaces the old on/off toggle)
    val vadAutoStop: Boolean = true, // Silero VAD: auto-stop when the speaker pauses
    /**
     * Show the result and wait before inserting it. Off by default: the field the user is
     * already looking at is a better place to read new text than a sheet showing it out of
     * context, and the review step cost every dictation 2-6s. On restores the old flow.
     */
    val reviewBeforeInsert: Boolean = false,
    val bubbleOnlyOnFields: Boolean = true, // show the bubble only while a text field is focused (needs accessibility)
    val hasCompletedOnboarding: Boolean = false, // first-run onboarding shown once; re-launchable from Settings
    // Experimental: Parakeet vocab-bias via sherpa hotwords + modified_beam_search. Off by
    // default — that decode path has an open upstream bug (k2-fsa/sherpa-onnx#3267) that
    // hallucinates or returns empty text on ~20% of NeMo-TDT requests; greedy_search (used
    // otherwise) is unaffected. See LocalParakeetStt for the full story.
    val parakeetHotwordsExperimental: Boolean = false,
) {
    /**
     * Whether to run the LLM polish layer on dictation. On by default — onboarding downloads
     * the polish model up front, and [RewriteActivity] falls back to the deterministic text
     * whenever the model is missing or over-edits. Dial it down via [polishLevel].
     */
    val llmPolishEnabled: Boolean
        get() = polishLevel != PolishLevel.OFF
    /** Cloud gate: needs an API key before it can rewrite via a cloud provider. */
    val isConfigured: Boolean get() = apiKey.isNotBlank()

    /** Self-hosted transcription servers may authenticate through the network. */
    val isSttConfigured: Boolean get() = sttProvider == "custom" || sttKey.isNotBlank()

    /** Resolved STT endpoint (custom override, else the provider default). */
    val sttEndpointResolved: String
        get() = if (sttProvider == "custom") sttEndpoint.trim()
                else Defaults.STT_PROVIDERS[sttProvider]?.endpoint.orEmpty()

    /** Resolved STT model (explicit override, else the provider default). */
    val sttModelResolved: String
        get() = sttModel.trim().ifEmpty {
            Defaults.STT_PROVIDERS[sttProvider]?.defaultModel.orEmpty()
        }
}

private val Context.dataStore: DataStore<Preferences> by preferencesDataStore(name = "settings")

class SettingsRepository(private val context: Context) {

    private object Keys {
        val PROVIDER = stringPreferencesKey("provider")
        val MODEL = stringPreferencesKey("model")
        val CUSTOM_ENDPOINT = stringPreferencesKey("customEndpoint")
        val API_KEY = stringPreferencesKey("apiKey")
        val VOICE = stringPreferencesKey("voice")
        val ANTI_AI = booleanPreferencesKey("antiAI")
        val TEMPERATURE = doublePreferencesKey("temperature")
        val STT_PROVIDER = stringPreferencesKey("sttProvider")
        val STT_ENDPOINT = stringPreferencesKey("sttEndpoint")
        val STT_KEY = stringPreferencesKey("sttKey")
        val STT_MODEL = stringPreferencesKey("sttModel")
        val STT_LANGUAGE = stringPreferencesKey("sttLanguage")
        val DEFAULT_MODE = stringPreferencesKey("defaultMode")
        val DETERMINISTIC_CLEANUP = booleanPreferencesKey("deterministicCleanup")
        val AUTO_CAPITALIZE = booleanPreferencesKey("autoCapitalize")
        val POLISH_LEVEL = stringPreferencesKey("polishLevel")
        val VAD_AUTO_STOP = booleanPreferencesKey("vadAutoStop")
        val REVIEW_BEFORE_INSERT = booleanPreferencesKey("reviewBeforeInsert")
        val BUBBLE_ONLY_ON_FIELDS = booleanPreferencesKey("bubbleOnlyOnFields")
        val HAS_COMPLETED_ONBOARDING = booleanPreferencesKey("hasCompletedOnboarding")
        val PARAKEET_HOTWORDS_EXPERIMENTAL = booleanPreferencesKey("parakeetHotwordsExperimental")
    }

    val settings: Flow<Settings> = context.dataStore.data.map { p ->
        val defaults = Settings()
        Settings(
            provider = p[Keys.PROVIDER] ?: defaults.provider,
            model = p[Keys.MODEL] ?: defaults.model,
            customEndpoint = p[Keys.CUSTOM_ENDPOINT] ?: defaults.customEndpoint,
            apiKey = p[Keys.API_KEY] ?: defaults.apiKey,
            voice = p[Keys.VOICE] ?: defaults.voice,
            antiAI = p[Keys.ANTI_AI] ?: defaults.antiAI,
            temperature = p[Keys.TEMPERATURE] ?: defaults.temperature,
            sttProvider = p[Keys.STT_PROVIDER] ?: defaults.sttProvider,
            sttEndpoint = p[Keys.STT_ENDPOINT] ?: defaults.sttEndpoint,
            sttKey = p[Keys.STT_KEY] ?: defaults.sttKey,
            sttModel = p[Keys.STT_MODEL] ?: defaults.sttModel,
            sttLanguage = DictationLanguage.normalize(p[Keys.STT_LANGUAGE] ?: defaults.sttLanguage),
            defaultMode = p[Keys.DEFAULT_MODE] ?: defaults.defaultMode,
            deterministicCleanup = p[Keys.DETERMINISTIC_CLEANUP] ?: defaults.deterministicCleanup,
            autoCapitalize = p[Keys.AUTO_CAPITALIZE] ?: defaults.autoCapitalize,
            polishLevel = PolishLevel.from(p[Keys.POLISH_LEVEL]),
            vadAutoStop = p[Keys.VAD_AUTO_STOP] ?: defaults.vadAutoStop,
            reviewBeforeInsert = p[Keys.REVIEW_BEFORE_INSERT] ?: defaults.reviewBeforeInsert,
            bubbleOnlyOnFields = p[Keys.BUBBLE_ONLY_ON_FIELDS] ?: defaults.bubbleOnlyOnFields,
            hasCompletedOnboarding = p[Keys.HAS_COMPLETED_ONBOARDING] ?: defaults.hasCompletedOnboarding,
            parakeetHotwordsExperimental = p[Keys.PARAKEET_HOTWORDS_EXPERIMENTAL] ?: defaults.parakeetHotwordsExperimental,
        )
    }

    suspend fun get(): Settings = settings.first()

    suspend fun save(s: Settings) {
        context.dataStore.edit { p ->
            p[Keys.PROVIDER] = s.provider
            p[Keys.MODEL] = s.model
            p[Keys.CUSTOM_ENDPOINT] = s.customEndpoint
            p[Keys.API_KEY] = s.apiKey
            p[Keys.VOICE] = s.voice
            p[Keys.ANTI_AI] = s.antiAI
            p[Keys.TEMPERATURE] = s.temperature
            p[Keys.STT_PROVIDER] = s.sttProvider
            p[Keys.STT_ENDPOINT] = s.sttEndpoint
            p[Keys.STT_KEY] = s.sttKey
            p[Keys.STT_MODEL] = s.sttModel
            p[Keys.STT_LANGUAGE] = DictationLanguage.normalize(s.sttLanguage)
            p[Keys.DEFAULT_MODE] = s.defaultMode
            p[Keys.DETERMINISTIC_CLEANUP] = s.deterministicCleanup
            p[Keys.AUTO_CAPITALIZE] = s.autoCapitalize
            p[Keys.POLISH_LEVEL] = s.polishLevel.key
            p[Keys.VAD_AUTO_STOP] = s.vadAutoStop
            p[Keys.REVIEW_BEFORE_INSERT] = s.reviewBeforeInsert
            p[Keys.BUBBLE_ONLY_ON_FIELDS] = s.bubbleOnlyOnFields
            p[Keys.HAS_COMPLETED_ONBOARDING] = s.hasCompletedOnboarding
            p[Keys.PARAKEET_HOTWORDS_EXPERIMENTAL] = s.parakeetHotwordsExperimental
        }
    }

    /** Persist just the onboarding-complete flag without disturbing other prefs. */
    suspend fun setOnboardingComplete(complete: Boolean) {
        context.dataStore.edit { it[Keys.HAS_COMPLETED_ONBOARDING] = complete }
    }
}
