package com.voicerewriter

import android.app.Activity
import android.content.Context
import com.google.android.play.core.review.ReviewManagerFactory

/**
 * When, if ever, to ask for a Play rating.
 *
 * ## What cannot be known
 *
 * Whether someone has already rated the app. Play exposes no API for it, and the in-app review
 * API is deliberately opaque: `launchReviewFlow` completes identically whether the sheet was
 * shown, dismissed, submitted, or silently suppressed by Play's own quota. There is no score, no
 * "did they review" boolean, and no way to ask later.
 *
 * So the gate cannot be "have they rated". It is "have we asked", plus "is this person visibly
 * getting value", plus "is right now a good moment" — and then we ask once and never again.
 * [tappedRateRow] stands in for the rest: someone who went to Settings and tapped Rate OpenWispr
 * has already been handed the listing, and asking them again is asking twice.
 *
 * ## Why these signals
 *
 * All four come from counters the app already keeps for the Home screen, so this adds no
 * tracking of any kind. One consequence worth stating plainly: [DictationHistory.record] does
 * nothing when the user has turned history off, so their counters never move and they are never
 * asked. That is the right outcome — someone who opted out of local history has not opted into
 * being measured for a prompt — and it is a deliberate choice rather than an oversight.
 */
object RatePrompt {

    private const val PREFS = "rate_prompt"
    private const val KEY_ASKED_AT = "asked_at"
    private const val KEY_TAPPED_ROW = "tapped_row"

    /** Enough dictations that the app has clearly stuck rather than been tried once. */
    const val MIN_DICTATIONS = 20

    /** Spread over days, so a single long session on day one does not qualify. */
    const val MIN_STREAK_DAYS = 3

    /**
     * How well it has to have been going.
     *
     * `accepted` means the text went in and was not edited afterwards, so this is the closest
     * thing the app has to "it worked". Asking someone with a 40% accept rate to rate us is
     * asking for the one-star we would deserve, and insertion failing is the single most common
     * complaint in the tracker.
     */
    const val MIN_ACCEPT_RATE = 70

    /**
     * Everything the decision depends on, as plain values.
     *
     * Separated from the reading of it so the rule itself can be tested — the rule is the part
     * with judgement in it, and a rule that only runs inside an Activity on a device is a rule
     * nobody checks.
     */
    data class Signals(
        val fromPlay: Boolean,
        val alreadyAsked: Boolean,
        val tappedRateRow: Boolean,
        val dictations: Int,
        val streakDays: Int,
        val acceptRate: Int,
        val lastDictationAccepted: Boolean,
    )

    /**
     * The rule. Every clause is a veto; there is no scoring.
     *
     * [lastDictationAccepted] is the "right now" clause the lifetime rates cannot provide: a
     * long, happy history still ends in a failed insert sometimes, and that is the worst possible
     * second to put a rating sheet on screen. Play forbids a "do you like the app?" dialog in
     * front of the sheet, so this timing judgement is the only place such care can live.
     */
    fun shouldAsk(s: Signals): Boolean =
        s.fromPlay &&
            !s.alreadyAsked &&
            !s.tappedRateRow &&
            s.dictations >= MIN_DICTATIONS &&
            s.streakDays >= MIN_STREAK_DAYS &&
            s.acceptRate >= MIN_ACCEPT_RATE &&
            s.lastDictationAccepted

    private fun prefs(c: Context) = c.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun alreadyAsked(c: Context): Boolean = prefs(c).getLong(KEY_ASKED_AT, 0L) > 0L

    /** Record that we put the sheet up, whatever Play then chose to do with it. */
    fun markAsked(c: Context) {
        prefs(c).edit().putLong(KEY_ASKED_AT, System.currentTimeMillis()).apply()
    }

    /** Called from the Settings row, so we never also ask someone who went looking. */
    fun markTappedRateRow(c: Context) {
        prefs(c).edit().putBoolean(KEY_TAPPED_ROW, true).apply()
    }

    fun tappedRateRow(c: Context): Boolean = prefs(c).getBoolean(KEY_TAPPED_ROW, false)

    /** Gather [Signals] from what the app already records. */
    fun signals(c: Context): Signals {
        val stats = DictationHistory.stats(c)
        return Signals(
            fromPlay = InstallSource.isFromPlay(c),
            alreadyAsked = alreadyAsked(c),
            tappedRateRow = tappedRateRow(c),
            dictations = stats.total,
            streakDays = stats.streakDays,
            acceptRate = stats.acceptRate,
            // No history yet means no evidence the last one went well, so this reads false and
            // the gate declines — which is correct: with no feed there is nothing to judge.
            lastDictationAccepted = DictationHistory.all(c).firstOrNull()?.accepted == true,
        )
    }

    /**
     * Ask, if the rule says so. Safe to call on every resume.
     *
     * Marked as asked when the flow is *launched*, not when it completes, and not only on
     * success: Play's quota can swallow the sheet without telling us, and retrying every resume
     * in the hope of catching a quota refill is how an app ends up nagging.
     */
    fun maybeAsk(activity: Activity) {
        if (!shouldAsk(signals(activity))) return
        markAsked(activity)
        runCatching {
            val manager = ReviewManagerFactory.create(activity)
            manager.requestReviewFlow().addOnCompleteListener { task ->
                if (task.isSuccessful) {
                    runCatching { manager.launchReviewFlow(activity, task.result) }
                }
            }
        }
    }
}
