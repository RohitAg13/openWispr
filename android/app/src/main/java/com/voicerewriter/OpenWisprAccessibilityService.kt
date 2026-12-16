package com.voicerewriter

import android.accessibilityservice.AccessibilityService
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.util.Log
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo

/**
 * Makes "insert the rewrite into the field I was typing in" possible. An overlay
 * cannot write into other apps — only an IME, the owning app, or an accessibility
 * service can.
 *
 * Insertion is event-driven: RewriteActivity hands us the text and finishes; once
 * the *host* app regains window focus (we ignore our own windows), we paste the
 * clipboard into its focused editable field. Timed retries back this up in case
 * no focus event fires. This avoids the trap of inserting while our own activity
 * is still the active window.
 */
class OpenWisprAccessibilityService : AccessibilityService() {

    companion object {
        private const val TAG = "OpenWisprA11y"

        /**
         * How long to leave our text on the clipboard before putting the user's own clip back.
         *
         * ACTION_PASTE completes inline in a TextView, so in principle this could be zero. The
         * margin is for the fields that need the fallback in the first place: WebView and
         * Compose editors handle the action on their own queue, and restoring before the paste
         * lands would hand the field the user's old clip instead of the dictation — turning a
         * clipboard annoyance into a wrong insert, which is far worse. A second of the
         * dictation sitting on the clipboard is the cheaper side of that trade.
         */
        private const val CLIPBOARD_RESTORE_DELAY_MS = 1000L

        /**
         * Whether the clip we saved before pasting should go back on the clipboard.
         *
         * @param current what the clipboard holds now, or null if it can no longer be read
         * @param ours    the dictation we put there
         *
         * Restores when the clipboard still holds our dictation (the expected case), and also
         * when it can't be read: an unreadable clipboard here means the read permission went
         * away after we used it a moment ago, not that the user changed anything, so the
         * useful default is to put their clip back.
         *
         * Declines only when something *else* is on the clipboard, which means the user copied
         * in the window between the paste and now. Their copy is newer than our snapshot, and
         * overwriting it would be this same bug pointing the other way.
         */
        internal fun shouldRestoreClipboard(current: String?, ours: String): Boolean =
            current == null || current == ours

        @Volatile
        private var instance: OpenWisprAccessibilityService? = null

        /**
         * Package of the last non-self app to take window focus. The dictation
         * pipeline reads this to decide whether the target is a code/terminal field
         * (where spoken "dot"/"slash"/"dash" should pass through as words).
         */
        @Volatile
        var lastHostPackage: String? = null
            private set

        /**
         * System surfaces whose window-state changes must NOT be mistaken for the
         * dictation target. The status bar / notification shade / nav bar all report
         * as "com.android.systemui", and the keyboard reports as an input-method
         * package — neither is the app the user is dictating into, so letting them
         * overwrite [lastHostPackage] is what made history entries read "System UI".
         */
        private val NON_HOST_PACKAGES = setOf(
            "com.android.systemui", "android", "com.android.launcher", "com.sec.android.app.launcher",
        )

        private fun isHostPackage(pkg: String, self: String): Boolean =
            pkg != self && pkg !in NON_HOST_PACKAGES &&
                !pkg.contains("inputmethod") && !pkg.contains("honeyboard")

        private val LAUNCHER_PACKAGES = setOf(
            "com.android.launcher", "com.sec.android.app.launcher",
        )

        /**
         * Screens the bubble must never be drawn over, matched on the window's class name.
         *
         * Needed because the obvious signals don't work. Measured on a UPI PIN pad
         * (Galaxy S25, Android 17): the field is a plain `android.widget.EditText` that
         * reports `isEditable=true` and **`isPassword=false`**, its accessibility window is
         * titled "GPay" exactly like the rest of the app, and it runs inside the payment
         * app's own package — so node flags, window title and package all fail to tell it
         * apart from an ordinary search box. The class name is the one thing that does.
         *
         * `org.npci.upi.security.pinactivitycomponent` is the NPCI Common Library, the
         * shared PIN component every UPI app in India hosts in-process (GPay, PhonePe,
         * Paytm, BHIM, bank apps), which is why one prefix covers the ecosystem.
         *
         * Matched as a prefix on the *package* portion of the class, not a substring
         * search for words like "pin" or "password" — those collide with innocent class
         * names (Pinterest, any Spinner screen) and would silently kill dictation there.
         */
        private val CREDENTIAL_SCREEN_PREFIXES = listOf(
            "org.npci.upi.security.pinactivitycomponent",
        )

        private fun isCredentialScreen(cls: String?): Boolean {
            cls ?: return false
            return CREDENTIAL_SCREEN_PREFIXES.any { cls.startsWith(it) }
        }

        /** True when the user has enabled the service in Accessibility settings. */
        val isEnabled: Boolean get() = instance != null

        /**
         * Insert [text] into the host app's focused field as soon as that app is
         * back in front. Returns true if the service is running (so the caller knows
         * auto-insert will be attempted). Call from the main thread.
         *
         * [clipboardBefore] is the user's clipboard as the *caller* saw it, which only
         * the focused app can read (see RewriteActivity.clipboardSnapshot). Passed in so
         * the paste fallback can put it back; null just means no restore is possible.
         */
        fun enqueueInsert(text: String, clipboardBefore: ClipData? = null): Boolean {
            val svc = instance ?: return false
            svc.startInsert(text, clipboardBefore)
            return true
        }

        /**
         * Turn the service off at the user's request, from outside the service.
         *
         * This is the only lever that actually helps against apps which refuse to run while any
         * accessibility service is enabled — banking and payment apps in particular. They read
         * the system's list of *enabled* services; they do not care whether ours is doing
         * anything. Narrowing the event mask or idling makes no difference, so the only answer
         * is to genuinely leave that list, which is what disableSelf() does.
         *
         * Deliberately one-way: nothing can re-enable its own accessibility service, by design.
         * Re-arming is a manual trip to Settings.
         *
         * Returns false when the service was not running to begin with.
         */
        fun disableFromUser(): Boolean {
            val svc = instance ?: return false
            svc.main.post { svc.disableSelf() }
            return true
        }

        /** Re-check focus now (e.g. when the bubble (re)starts) so it shows if a field is already focused. */
        fun reevaluate() {
            val svc = instance ?: return
            svc.main.post { svc.evaluateFieldFocus() }
        }
    }

    private val main = Handler(Looper.getMainLooper())

    /**
     * Separate from [main] purely so the clipboard restore survives: [attemptInsert] clears
     * main's whole queue the moment an insert lands, which would cancel the restore we just
     * posted.
     */
    private val clip = Handler(Looper.getMainLooper())
    @Volatile private var pendingText: String? = null

    /**
     * The user's pre-dictation clip, handed to us by the caller that could still read it.
     * Held only for the length of one insert and never logged — it is the user's own data,
     * and on this path it is whatever they last copied.
     */
    private var savedClip: ClipData? = null
    private val retryDelays = longArrayOf(250, 500, 900, 1400, 2000)

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        Log.i(TAG, "service connected")
        // Re-enabling us in system Settings is how a user turns dictation back on after the
        // banking off-switch. That switch also stopped the bubble, and nothing in system
        // Settings can restart it, so this is the only place the other half can be restored.
        // No-op unless the off-switch is what stopped it.
        SetupUtils.resumeBubbleIfSuspended(this)
        // Now that focus detection is available, let the bubble switch to its
        // "only show on text fields" behavior (it starts always-visible without us).
        BubbleService.instance?.refreshGating()
        main.post { evaluateFieldFocus() }
    }

    /** Debounced re-check of whether a host text field is focused (drives the bubble). */
    private val fieldCheck = Runnable { evaluateFieldFocus() }

    /**
     * Whether the screen in front of the user is a credential entry screen (see
     * [CREDENTIAL_SCREEN_PREFIXES]).
     *
     * A latch rather than something recomputed per check, because the accessibility
     * window list exposes no activity name — only the window-state event carries the
     * class, so the answer has to be remembered between events. Updated from host-app
     * and launcher window changes only: the notification shade and the keyboard must
     * not clear it, or pulling the shade down over a PIN pad and letting it go would
     * bring the bubble straight back.
     */
    private var onCredentialScreen = false

    /**
     * Tell the bubble whether the user can currently type somewhere. Skips our own
     * windows so the recording sheet doesn't flap the bubble.
     *
     * Two independent signals, OR'd: an open keyboard, and a focused editable node.
     * The node scan alone is what left the bubble missing in Samsung Notes, Claude and
     * ChatGPT (#69, #70) — plenty of apps never surface their composer as a focused
     * editable we can see, whether because it's a Compose/WebView field, a custom
     * editor, or a node the app marked sensitive (Android 14+ hides those from
     * services that aren't declared accessibility tools). The keyboard is the more
     * reliable of the two: if an IME has a window up, something editable has focus,
     * however the app chose to draw it.
     */
    private fun evaluateFieldFocus() {
        // Scan all interactive windows, not just rootInActiveWindow — across an app
        // switch the "active window" can be null/transient, which left the bubble
        // stuck. The focused editable lives in whichever window holds input focus.
        val wins = try { windows } catch (_: Exception) { null }
        if (wins.isNullOrEmpty()) {
            val root = rootInActiveWindow ?: return
            if (root.packageName == packageName) return
            val f = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
            val editable = f != null && f.isEditable && !f.isPassword
            @Suppress("DEPRECATION") f?.recycle()
            Log.d(TAG, "fieldFocus(fallback) editable=$editable cred=$onCredentialScreen")
            BubbleService.instance?.setFieldFocused(editable && !onCredentialScreen)
            return
        }
        var editable = false
        var imeOpen = false
        var passwordFocused = false
        var ourModalActive = false
        for (w in wins) {
            // Checked before w.root, which an IME window need not give us at all.
            if (w.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD) { imeOpen = true; continue }
            val root = w.root ?: continue
            if (root.packageName == packageName) {
                // Our recording/transform sheet (an activity) — don't flap the bubble.
                // The bubble's own overlay window is harmless; only the modal counts.
                if (w.type == AccessibilityWindowInfo.TYPE_APPLICATION) ourModalActive = true
                continue
            }
            val f = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
            if (f != null) {
                if (f.isEditable) {
                    if (f.isPassword) passwordFocused = true else editable = true
                }
                @Suppress("DEPRECATION") f.recycle()
            }
            if (editable) break
        }
        if (ourModalActive) return // leave the bubble as-is while our sheet is up
        // A veto, not another OR'd signal: on a credential screen the keyboard is
        // usually open, so `imeOpen` alone would put the bubble back up.
        val sensitive = passwordFocused || onCredentialScreen
        Log.d(
            TAG,
            "fieldFocus editable=$editable ime=$imeOpen pw=$passwordFocused " +
                "cred=$onCredentialScreen host=$lastHostPackage",
        )
        BubbleService.instance?.setFieldFocused(!sensitive && (editable || imeOpen))
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        event ?: return
        // Track the foreground host app (cheap: window changes are infrequent) so the
        // dictation pipeline can adapt normalization to code/terminal fields.
        if (event.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
            val pkg = event.packageName?.toString()
            if (pkg != null && isHostPackage(pkg, packageName)) {
                lastHostPackage = pkg
                onCredentialScreen = isCredentialScreen(event.className?.toString())
                if (onCredentialScreen) {
                    // Hide now, without waiting for the 120 ms debounce below. The bubble is
                    // usually already up from the screen the user came *from* — a payment
                    // summary with a focused field — so by the time a debounced re-check runs,
                    // it has already been composited over the PIN pad for a visible moment.
                    // Measured as a one-sample flash before this line existed.
                    //
                    // Safe to short-circuit in this direction only: hiding early costs at most
                    // a bubble that reappears 120 ms later, while showing early is what would
                    // need the full window scan to get right.
                    BubbleService.instance?.setFieldFocused(false)
                }
            } else if (pkg in LAUNCHER_PACKAGES) {
                // Going home ends the payment flow; without this the latch would stay
                // set and suppress the bubble in the launcher's own search field.
                onCredentialScreen = false
            }
        }
        // Drive the field-gated bubble: re-check focus on any event that can change it
        // (coalesced — content-changed and windows-changed both fire in bursts).
        // TYPE_WINDOWS_CHANGED is what tells us the keyboard came or went: dismissing
        // an IME needn't touch focus or window state, so without it the bubble would
        // stay up after the keyboard slid away.
        when (event.eventType) {
            AccessibilityEvent.TYPE_VIEW_FOCUSED,
            AccessibilityEvent.TYPE_VIEW_TEXT_SELECTION_CHANGED,
            AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED,
            AccessibilityEvent.TYPE_WINDOWS_CHANGED,
            AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED -> {
                main.removeCallbacks(fieldCheck)
                main.postDelayed(fieldCheck, 120)
            }
        }
        if (pendingText == null) return
        when (event.eventType) {
            AccessibilityEvent.TYPE_VIEW_FOCUSED,
            AccessibilityEvent.TYPE_VIEW_TEXT_SELECTION_CHANGED,
            AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED,
            AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED -> {
                val pkg = event.packageName
                if (pkg != null && pkg != packageName) attemptInsert()
            }
        }
    }

    override fun onInterrupt() {}

    override fun onDestroy() {
        super.onDestroy()
        main.removeCallbacks(fieldCheck)
        clip.removeCallbacksAndMessages(null)
        if (instance === this) instance = null
        // Service gone — focus detection is impossible, so let the bubble show always.
        BubbleService.instance?.refreshGating()
    }

    // ---------------- insertion ----------------

    private fun startInsert(text: String, clipboardBefore: ClipData? = null) {
        // Note: we deliberately do NOT stage the clipboard here. The common insert path
        // writes the text straight into the field (ACTION_SET_TEXT) without touching the
        // clipboard, so a successful dictation no longer clobbers what the user had copied.
        // The clipboard is only used as a fallback (see attemptInsert / the give-up branch).
        pendingText = text
        savedClip = clipboardBefore
        main.removeCallbacksAndMessages(null)
        // Backstop retries in case the focus event doesn't arrive.
        for (delay in retryDelays) main.postDelayed({ attemptInsert() }, delay)
        // Give up after the last retry: no field ever focused — fall back to a clipboard copy.
        main.postDelayed({
            val t = pendingText
            if (t != null) {
                pendingText = null
                // No restore on this path: here the clipboard IS the delivery, and taking the
                // dictation back off it would leave the user with nothing at all.
                savedClip = null
                setClipboard(t)
                // Say what happened. Reaching here means accessibility is running and we still
                // couldn't find an editable node to write into — which is the normal outcome in
                // apps that don't expose their composer (#78), not something the user did.
                //
                // Android 13+ raises its own "Copied" confirmation for the clipboard write, but
                // that reports a success and names no failure, so the dictation reads as having
                // worked while the field stays empty. This is the only place that says otherwise.
                //
                // Deliberately not the same as the no-accessibility path in acceptVoice, which
                // stays silent: a user who declined the permission gets the clipboard by choice
                // and doesn't need telling after every dictation.
                //
                // Said on the bubble rather than in a toast of ours: this service runs in the
                // background, and Android drops background toasts before they reach the screen.
                BubbleService.instance?.showClipboardFallback()
            }
        }, retryDelays.last() + 300)
    }

    /** Try once to insert into the host app's focused editable field. */
    private fun attemptInsert() {
        val text = pendingText ?: return
        val node = findHostFocusedEditable() ?: return
        var viaPaste = false
        val ok = try {
            // Prefer a clipboard-free splice at the cursor; fall back to paste only when
            // we can't determine the cursor (e.g. some WebView fields).
            insertAtCursor(node, text) || run { viaPaste = true; pasteViaClipboard(node, text) }
        } catch (e: Exception) {
            Log.e(TAG, "insert action failed", e); false
        } finally {
            @Suppress("DEPRECATION") node.recycle()
        }
        if (ok) {
            // Worth distinguishing: the paste path leaves the dictation on the clipboard,
            // overwriting whatever the user had copied, and on Android 13+ the system shows
            // its own "Copied" confirmation for it. Both read as success without this.
            Log.i(TAG, if (viaPaste) "inserted via clipboard paste (restore scheduled)"
                       else "inserted at cursor (clipboard untouched)")
            pendingText = null
            main.removeCallbacksAndMessages(null)
            // The haptic tick is the confirmation. A toast on top of text visibly appearing in
            // the field is telling the user something they can already see.
            vibrateTick()
            // The bubble says so too, briefly. Not redundant with the text appearing: the field
            // may be scrolled, hidden behind the keyboard, or simply not where the user is
            // looking — and this is the only signal that tells a real insert apart from the
            // clipboard fallback below, which from the user's side looks identical.
            BubbleService.instance?.showInserted()
        }
    }

    /**
     * Clipboard-free insert: splice [insert] in at the cursor (replacing any active
     * selection) via ACTION_SET_TEXT, then place the cursor after it. Returns false when
     * the cursor can't be determined in a non-empty field, so the caller can fall back to
     * paste. This is the path that keeps the clipboard untouched on a normal dictation.
     */
    private fun insertAtCursor(node: AccessibilityNodeInfo, insert: String): Boolean {
        val current = node.text?.toString() ?: ""
        val selA = node.textSelectionStart
        val selB = node.textSelectionEnd
        val (start, end) = when {
            selA in 0..current.length && selB in 0..current.length ->
                minOf(selA, selB) to maxOf(selA, selB)
            current.isEmpty() -> 0 to 0
            else -> return false // unknown cursor in a non-empty field — let paste handle it
        }
        val newText = current.substring(0, start) + insert + current.substring(end)
        val setArgs = Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, newText)
        }
        if (!node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, setArgs)) return false
        val cursor = start + insert.length
        val selArgs = Bundle().apply {
            putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_START_INT, cursor)
            putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_END_INT, cursor)
        }
        node.performAction(AccessibilityNodeInfo.ACTION_SET_SELECTION, selArgs)
        return true
    }

    /**
     * Fallback insert: stage on the clipboard and paste. Honors the cursor position the app
     * knows about even when it won't tell us, which is the whole reason this path exists
     * (only used when [insertAtCursor] can't work out where the cursor is).
     *
     * Puts the user's own clip back afterwards. Until this, a dictation that took this path
     * silently cost the user whatever they had copied — and it did so even when the insert
     * *succeeded*, which is why it read as "OpenWispr overwrites my clipboard" rather than as
     * a failure (#111, #100).
     *
     * The clip to put back comes from [savedClip], taken by RewriteActivity while it still
     * had focus, because we cannot read the clipboard from here: Android 10 limits reads to
     * the focused app and the active IME, which an Android 16 Pixel enforces against this
     * service (ClipboardAccessTest.a02). [readClipboard] is tried anyway as a fallback — it
     * works below Android 10, and would start working again if the platform ever relaxed.
     * With neither, there is nothing to restore and the behavior is what it was before; the
     * log line says which happened.
     */
    private fun pasteViaClipboard(node: AccessibilityNodeInfo, text: String): Boolean {
        val saved = savedClip ?: readClipboard()
        setClipboard(text)
        val pasted = node.performAction(AccessibilityNodeInfo.ACTION_PASTE)
        // Only once the paste has actually been taken. A refused action means a retry is still
        // coming (see the retryDelays schedule), and that retry needs the saved clip to still
        // be here — restoring now would spend it on an insert that never happened and leave the
        // next attempt's dictation on the clipboard for good.
        if (pasted && saved != null) {
            scheduleClipboardRestore(saved, text)
        } else if (saved == null) {
            Log.i(TAG, "no clip to restore — the dictation stays on the clipboard")
        }
        return pasted
    }

    /** The user's current clip, or null when Android won't let us read it (see above). */
    private fun readClipboard(): ClipData? = try {
        val cb = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        if (cb.hasPrimaryClip()) cb.primaryClip else null
    } catch (e: Exception) {
        // SecurityException on some OEM builds rather than a null return.
        Log.w(TAG, "clipboard read refused", e)
        null
    }

    /**
     * Put [saved] back once the host app has taken [ours] off the clipboard.
     *
     * Skips the restore if the clipboard no longer holds [ours]: the user copying something
     * of their own in the window between the paste and here means the newest clip is theirs,
     * and putting our older snapshot back over it would be the same bug in reverse.
     *
     * That guard only bites below Android 10 — above it the read comes back null and the
     * restore goes ahead, which is the right default (see [shouldRestoreClipboard]) but does
     * mean a user who copies something within [CLIPBOARD_RESTORE_DELAY_MS] of a fallback
     * insert loses it. There is no way to detect that from here; the delay is kept short for
     * exactly this reason.
     */
    private fun scheduleClipboardRestore(saved: ClipData, ours: String) {
        savedClip = null
        clip.removeCallbacksAndMessages(null)
        clip.postDelayed({
            val current = readClipboard()
                ?.takeIf { it.itemCount > 0 }
                ?.getItemAt(0)?.coerceToText(this)?.toString()
            if (!shouldRestoreClipboard(current, ours)) {
                Log.i(TAG, "clipboard changed since the paste — leaving the newer clip")
                return@postDelayed
            }
            try {
                val cb = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                cb.setPrimaryClip(saved)
                Log.i(TAG, "clipboard restored after paste")
            } catch (e: Exception) {
                Log.w(TAG, "clipboard restore failed", e)
            }
        }, CLIPBOARD_RESTORE_DELAY_MS)
    }

    /** Focused editable node in the active window, only if it's NOT our own app. */
    private fun findHostFocusedEditable(): AccessibilityNodeInfo? {
        val root = rootInActiveWindow ?: return null
        if (root.packageName == packageName) return null // our sheet is still up
        val focused = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
        if (focused != null && focused.isEditable) return focused
        @Suppress("DEPRECATION") focused?.recycle()
        return null
    }

    private fun setClipboard(text: String) {
        val cb = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        cb.setPrimaryClip(ClipData.newPlainText("rewrite", text))
    }

    /** Light confirmation buzz when text lands in the field. */
    private fun vibrateTick() {
        val vibrator = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            getSystemService(VibratorManager::class.java)?.defaultVibrator
        } else {
            @Suppress("DEPRECATION") getSystemService(Vibrator::class.java)
        } ?: return
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                vibrator.vibrate(VibrationEffect.createOneShot(20, VibrationEffect.DEFAULT_AMPLITUDE))
            } else {
                @Suppress("DEPRECATION") vibrator.vibrate(20)
            }
        } catch (_: Exception) {}
    }
}
