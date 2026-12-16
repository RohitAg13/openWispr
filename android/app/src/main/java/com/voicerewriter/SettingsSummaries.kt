package com.voicerewriter

import kotlin.math.roundToInt

/**
 * The one-line summaries under each row of the Settings hub.
 *
 * The hub replaced a single page that listed every control, and the whole case for that trade is
 * that a row states its current value: you learn what the bubble is set to by reading the hub,
 * not by opening the bubble page and reading two sliders. That makes these strings load-bearing
 * rather than decorative — a summary that says "On" when the bubble is off, or that reports a
 * size the bubble does not have, is worse than the scrolling page it replaced, because it is
 * confidently wrong instead of merely long.
 *
 * So they live here as pure functions of saved state rather than inline in the composable: the
 * formatting is the part worth testing, and a composable is the one place it cannot be.
 */

/** How the hub names the transcription engine. Not the model — that is a detail of the page. */
internal fun engineLabel(sttProvider: String): String = when (sttProvider) {
    "local" -> "on-device"
    "groq" -> "Groq"
    "openai" -> "OpenAI"
    else -> "custom endpoint"
}

internal fun voiceSummary(sttLanguage: String, sttProvider: String): String =
    "${DictationLanguage.label(sttLanguage)} · ${engineLabel(sttProvider)}"

internal fun cleanupSummary(deterministicCleanup: Boolean, polishLevel: PolishLevel): String =
    buildString {
        append(if (deterministicCleanup) "Smart cleanup on" else "Smart cleanup off")
        append(" · AI polish ")
        append(if (polishLevel == PolishLevel.OFF) "off" else polishLevel.label.lowercase())
    }

/**
 * Size and opacity appear only when they are not the default.
 *
 * Almost nobody changes them, and "Only in text fields · 1.00× · 100%" spends the row's whole
 * width telling the overwhelming majority that nothing has been changed. Naming them only once
 * they differ also makes the row say something useful to the person who did change one.
 */
internal fun bubbleSummary(
    bubbleOn: Boolean,
    onlyOnFields: Boolean,
    scale: Float,
    opacity: Float,
): String {
    if (!bubbleOn) return "Off"
    return buildString {
        append(if (onlyOnFields) "Only in text fields" else "Always visible")
        val s = BubblePrefs.clampScale(scale)
        val o = BubblePrefs.clampOpacity(opacity)
        if (s != 1f) append(" · %.2f×".format(s))
        if (o != 1f) append(" · ${(o * 100).roundToInt()}%")
    }
}

internal fun privacySummary(keepHistory: Boolean, audioKeepDays: Int): String {
    if (!keepHistory) return "History off · nothing is saved"
    val audio = if (audioKeepDays == 0) "kept forever" else "kept $audioKeepDays days"
    return "History on · audio $audio"
}
