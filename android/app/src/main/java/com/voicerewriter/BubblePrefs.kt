package com.voicerewriter

import android.content.Context

/**
 * Persisted state for the floating bubble: whether the user wants it, and where they put it.
 *
 * Both used to live only in memory — `BubbleService.isRunning` (a `@Volatile` static cleared in
 * `onDestroy`) and the x/y inside `WindowManager.LayoutParams`. Neither survives the process, so
 * a reboot or a background kill silently turned the bubble off and moved it back to the top-left
 * default, and the Settings toggle rendered "off" because it was reading the dead service flag.
 * Reported from the Play listing; see [BootReceiver] for the other half of the fix.
 *
 * Deliberately SharedPreferences rather than the DataStore in [Settings]:
 *  - [BootReceiver] has to decide whether to start the service inside a broadcast receiver, where
 *    a synchronous read is the difference between working and needing a `goAsync()` dance.
 *  - The drag handler writes the position on every touch-up, which wants a cheap write, not a
 *    read-modify-write of the whole settings object.
 */
object BubblePrefs {

    private const val FILE = "bubble"
    private const val KEY_ENABLED = "enabled"
    private const val KEY_SUSPENDED = "suspended_for_banking"
    private const val KEY_X = "x"
    private const val KEY_Y = "y"
    private const val KEY_SCALE = "scale"
    private const val KEY_OPACITY = "opacity"

    /** Sentinel for "never positioned", so a genuine 0 coordinate is not mistaken for unset. */
    const val UNSET = Int.MIN_VALUE

    private fun prefs(ctx: Context) =
        ctx.applicationContext.getSharedPreferences(FILE, Context.MODE_PRIVATE)

    /**
     * Whether the user has the bubble switched on. Written at the points that represent an actual
     * user decision ([SetupUtils.startBubble] / [SetupUtils.stopBubble] and drag-to-dismiss) rather
     * than in `onDestroy` — the system can destroy a foreground service under memory pressure, and
     * treating that as "the user turned it off" would reintroduce the bug from the other side.
     */
    fun enabled(ctx: Context): Boolean = prefs(ctx).getBoolean(KEY_ENABLED, false)

    fun setEnabled(ctx: Context, on: Boolean) {
        prefs(ctx).edit().putBoolean(KEY_ENABLED, on).apply()
    }

    /**
     * Whether the bubble is off only because the banking off-switch stopped it, as opposed to
     * the user switching it off themselves.
     *
     * The off-switch stops the accessibility service *and* the bubble, because a payment app
     * may object to either. But only accessibility can be turned back on from system Settings,
     * and nothing there knows about the bubble — so without this flag, one use of the off
     * switch left the bubble permanently gone: [enabled] is persisted, so a reboot didn't
     * bring it back either, and the user had to find the separate Bubble toggle to recover.
     *
     * Kept apart from [enabled] rather than inferred from it, because "off" has two meanings
     * that must not be conflated. Resurrecting a bubble the user deliberately switched off
     * would be the same bug pointing the other way.
     */
    fun suspendedForBanking(ctx: Context): Boolean = prefs(ctx).getBoolean(KEY_SUSPENDED, false)

    fun setSuspendedForBanking(ctx: Context, on: Boolean) {
        prefs(ctx).edit().putBoolean(KEY_SUSPENDED, on).apply()
    }

    // ---- Appearance ----
    //
    // Size and resting opacity are the two things people ask to change about a floating overlay,
    // and both are stored here rather than in the [Settings] DataStore for the same reason as the
    // position: [BubbleService] reads them while building the window, before any coroutine the
    // service could suspend in, and the Settings sliders write them on every drag.

    /**
     * Smallest the bubble may be made, as a multiple of its 48dp design size.
     *
     * 0.75 is a floor rather than a taste: it puts the circle at 36dp, already under the 48dp
     * minimum touch target, and the bubble is a target you hit without looking. Letting it go
     * smaller trades a setting people use once for a tap they miss every day.
     */
    const val MIN_SCALE = 0.75f

    /** Largest, by the design's rule that the bubble is never bigger than a thumb (48dp -> 72dp). */
    const val MAX_SCALE = 1.5f

    /**
     * Least opaque the bubble may be made at rest.
     *
     * A floor, because an overlay that cannot be seen can still be touched: the window keeps its
     * full touch area whatever it draws, so a bubble at 0 opacity swallows taps at a spot the user
     * can no longer find, and cannot be dragged to the dismiss target either. 0.35 is still faint
     * enough to read as "out of the way" against both light and dark apps.
     */
    const val MIN_OPACITY = 0.35f

    fun clampScale(v: Float): Float =
        if (v.isNaN()) 1f else v.coerceIn(MIN_SCALE, MAX_SCALE)

    fun clampOpacity(v: Float): Float =
        if (v.isNaN()) 1f else v.coerceIn(MIN_OPACITY, 1f)

    /**
     * Bubble size as a multiple of the design's 48dp. Clamped on read as well as write, so a value
     * left by an older or newer build — or a hand-edited prefs file — cannot produce a bubble that
     * is off-screen or too small to hit.
     */
    fun scale(ctx: Context): Float = clampScale(prefs(ctx).getFloat(KEY_SCALE, 1f))

    fun setScale(ctx: Context, v: Float) {
        prefs(ctx).edit().putFloat(KEY_SCALE, clampScale(v)).apply()
    }

    /**
     * How opaque the bubble is while resting. Applies to the idle and picked-up states only; see
     * [BubbleView.restOpacity] for why the states that report what the microphone is doing ignore
     * it.
     */
    fun opacity(ctx: Context): Float = clampOpacity(prefs(ctx).getFloat(KEY_OPACITY, 1f))

    fun setOpacity(ctx: Context, v: Float) {
        prefs(ctx).edit().putFloat(KEY_OPACITY, clampOpacity(v)).apply()
    }

    /** Last position the user dragged the bubble to, or [UNSET] before they ever moved it. */
    fun x(ctx: Context): Int = prefs(ctx).getInt(KEY_X, UNSET)

    fun y(ctx: Context): Int = prefs(ctx).getInt(KEY_Y, UNSET)

    fun setPosition(ctx: Context, x: Int, y: Int) {
        prefs(ctx).edit().putInt(KEY_X, x).putInt(KEY_Y, y).apply()
    }

    /**
     * Where to place the bubble on start: the saved point if there is one and it fits, otherwise
     * clamped into view, otherwise the default corner.
     *
     * Pulled out as a pure function so the clamping is testable without a device. The clamp is the
     * part that matters — a point saved in landscape, on a foldable's outer display, or in a
     * larger window can land outside the current screen, and a bubble drawn off-viewport can't be
     * dragged back. [screenW]/[screenH] are the current display size, [size] the bubble's width.
     */
    fun resolvePosition(
        savedX: Int,
        savedY: Int,
        defaultX: Int,
        defaultY: Int,
        screenW: Int,
        screenH: Int,
        size: Int,
    ): Pair<Int, Int> {
        if (savedX == UNSET || savedY == UNSET) return defaultX to defaultY
        // coerceAtLeast(0) guards the degenerate case where the bubble is wider than the screen,
        // which would otherwise make coerceIn throw on an inverted range.
        val maxX = (screenW - size).coerceAtLeast(0)
        val maxY = (screenH - size).coerceAtLeast(0)
        return savedX.coerceIn(0, maxX) to savedY.coerceIn(0, maxY)
    }
}
