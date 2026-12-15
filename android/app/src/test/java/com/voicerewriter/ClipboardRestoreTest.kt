package com.voicerewriter

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * When OpenWispr can't work out where the cursor is, it falls back to putting the dictation on
 * the clipboard and pressing paste. That path worked — and quietly cost the user whatever they
 * had copied, *even when the insert succeeded* (#111, #100). The fix saves their clip first and
 * puts it back after.
 *
 * The decision of whether to put it back is the part that can be wrong in a way nobody would
 * notice, so it lives in one pure function. Two mistakes are possible and they pull in opposite
 * directions: not restoring leaves the original bug in place, and restoring too eagerly
 * overwrites something the user copied *after* the paste — the same bug pointing backwards,
 * and the worse of the two, because the clip it destroys is one they chose deliberately.
 */
class ClipboardRestoreTest {

    private val dictation = "Das ist eine Testeingabe."

    @Test
    fun restores_when_the_clipboard_still_holds_our_dictation() {
        // The expected case: we pasted, nothing else touched the clipboard, so the dictation
        // is still sitting on it and the user's own clip belongs back there.
        assertTrue(
            OpenWisprAccessibilityService.shouldRestoreClipboard(dictation, dictation),
        )
    }

    @Test
    fun restores_when_the_clipboard_can_no_longer_be_read() {
        // From Android 10 only the focused app and the active IME may read the clipboard, so a
        // background service's read can come back empty at any moment. Reaching here means an
        // earlier read *did* succeed (there is a saved clip to restore), so a null now is the
        // permission going away, not the user copying something. Giving up would leave our
        // dictation on the clipboard — exactly the bug being fixed.
        assertTrue(
            OpenWisprAccessibilityService.shouldRestoreClipboard(null, dictation),
        )
    }

    @Test
    fun leaves_a_clip_the_user_copied_after_the_paste() {
        // The user copied in the window between the paste and the restore. Their copy is newer
        // than our snapshot, and putting the snapshot back would destroy it.
        assertFalse(
            OpenWisprAccessibilityService.shouldRestoreClipboard("https://example.com", dictation),
        )
    }

    @Test
    fun leaves_an_empty_clip_the_user_made_themselves() {
        // Clearing the clipboard is something a user does on purpose — after copying a password,
        // say. An empty string is not the same as an unreadable clipboard, and must not be
        // treated as one.
        assertFalse(
            OpenWisprAccessibilityService.shouldRestoreClipboard("", dictation),
        )
    }

    @Test
    fun a_clip_that_merely_contains_the_dictation_is_not_the_dictation() {
        // Guards the comparison against being loosened to a contains/startsWith check. The host
        // app pasting our text into a field does not change the clipboard; text on the clipboard
        // that is longer than what we put there came from somewhere else.
        assertFalse(
            OpenWisprAccessibilityService.shouldRestoreClipboard("$dictation Und noch mehr.", dictation),
        )
    }
}
