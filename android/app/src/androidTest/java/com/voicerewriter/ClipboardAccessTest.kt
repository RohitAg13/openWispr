package com.voicerewriter

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.Build
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.FixMethodOrder
import org.junit.Test
import org.junit.runners.MethodSorters

/**
 * Pins the platform fact the clipboard fix is built on.
 *
 * OpenWispr's paste fallback used to cost the user whatever they had copied, even when the
 * insert succeeded (#111, #100). The obvious fix — save the clipboard, paste, put it back —
 * cannot be written inside [OpenWisprAccessibilityService], because from Android 10 only the
 * focused app and the active IME may *read* the clipboard, and a background accessibility
 * service is neither. A save/restore written there would compile, run, log success and
 * restore nothing.
 *
 * That is measured here rather than taken on faith: no unit test can answer it (Robolectric's
 * ClipboardManager has no focus rules), and the answer is what moved the snapshot up into
 * RewriteActivity, which *is* the focused app while a dictation is happening.
 *
 * [a02] failing would be good news: it would mean the read restriction had been relaxed and
 * the service could do its own save/restore again. Treat it as a prompt to simplify, not as
 * a break.
 *
 * Run with tools/device-test/run.sh — never connectedAndroidTest, which uninstalls the app in
 * teardown and takes the user's models and settings with it.
 */
@FixMethodOrder(MethodSorters.NAME_ASCENDING)
class ClipboardAccessTest {

    private val ctx: Context
        get() = InstrumentationRegistry.getInstrumentation().targetContext

    private val cb: ClipboardManager
        get() = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager

    /** Exactly what the service's own readClipboard() does, including the null-vs-throw split. */
    private fun read(): String? = try {
        if (cb.hasPrimaryClip()) cb.primaryClip?.getItemAt(0)?.coerceToText(ctx)?.toString() else null
    } catch (_: SecurityException) {
        null
    }

    private fun write(text: String) = cb.setPrimaryClip(ClipData.newPlainText("test", text))

    @Test
    fun a01_writing_the_clipboard_works_from_the_background() {
        // The precondition for the fallback existing at all, and for the restore being able to
        // run. Writes were never restricted the way reads were; if that ever changes, the paste
        // path is dead and the "copied to clipboard" message the bubble shows becomes a lie.
        write("openwispr-write-probe")
    }

    @Test
    fun a02_reading_the_clipboard_is_blocked_from_the_background() {
        write("openwispr-read-probe")
        val got = read()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            assertNull(
                "a background process could read the clipboard on API ${Build.VERSION.SDK_INT} — " +
                    "the focused-app/IME restriction has been relaxed, so the service can save " +
                    "and restore for itself and the RewriteActivity snapshot is no longer needed",
                got,
            )
        } else {
            // Below Android 10 there is no restriction, so the service's own readClipboard()
            // fallback is the one that runs and this is the round trip it depends on.
            assertNotNull("clipboard unreadable on API ${Build.VERSION.SDK_INT}", got)
            assertEquals("openwispr-read-probe", got)
        }
    }
}
