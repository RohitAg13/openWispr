package com.voicerewriter

import android.provider.Settings as AndroidSettings
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Regression test for #113: Android does not promise a canonical spelling of the component in
 * `Settings.Secure.enabled_accessibility_services`. It may store the fully qualified form
 * (`pkg/pkg.Service`) or the short form (`pkg/.Service`), and the original check compared the
 * raw string against the fully qualified spelling only — so on every device that stored the
 * short form, the app concluded auto-insert was unavailable and silently fell back to the
 * clipboard while the service was in fact running perfectly.
 *
 * That is the symptom behind the "always copying to clipboard" / "auto type-out doesn't work"
 * reports. It needs a device: Settings.Secure is stubbed out under JVM unit tests, so this
 * could never have been caught there — #113 shipped without a test for exactly that reason.
 *
 * Writing to Settings.Secure needs WRITE_SECURE_SETTINGS, which the app does not hold and
 * should never hold. The instrumentation's UiAutomation runs with shell privileges, so the
 * test can stage the values the app can only ever read.
 *
 * Run with `tools/device-test/run.sh com.voicerewriter.AccessibilityDetectionTest`.
 */
@RunWith(AndroidJUnit4::class)
class AccessibilityDetectionTest {

    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext
    private val key = AndroidSettings.Secure.ENABLED_ACCESSIBILITY_SERVICES
    private var original: String? = null

    private fun shell(cmd: String) {
        val fd = InstrumentationRegistry.getInstrumentation().uiAutomation.executeShellCommand(cmd)
        // Draining matters: the command is not guaranteed to have been applied until the pipe
        // closes, and a later read would otherwise race it.
        java.io.FileInputStream(fd.fileDescriptor).use { it.readBytes() }
    }

    private fun setEnabled(value: String?) {
        if (value == null) shell("settings delete secure $key") else shell("settings put secure $key $value")
    }

    private fun read() = AndroidSettings.Secure.getString(context.contentResolver, key)

    @Before
    fun capture() {
        original = read()
    }

    /** Restores whatever the device had, including "unset" — never leaves the setting altered. */
    @After
    fun restore() {
        setEnabled(original)
    }

    private val pkg get() = context.packageName
    private val service get() = OpenWisprAccessibilityService::class.java.name

    @Test
    fun fully_qualified_form_is_recognized() {
        setEnabled("$pkg/$service")
        assertTrue("FQ form not recognized: ${read()}", SetupUtils.accessibilityEnabled(context))
    }

    /** The #113 case. This is the assertion that failed before the fix. */
    @Test
    fun short_form_is_recognized() {
        val short = service.removePrefix(pkg)
        setEnabled("$pkg/$short")
        assertTrue("short form not recognized: ${read()}", SetupUtils.accessibilityEnabled(context))
    }

    /** Ours is rarely alone in the list, and it is not always first. */
    @Test
    fun recognized_alongside_other_services_in_either_form() {
        val other = "com.example.other/com.example.other.TheirService"
        setEnabled("$other:$pkg/$service")
        assertTrue("not found after another service", SetupUtils.accessibilityEnabled(context))

        setEnabled("$other:$pkg/${service.removePrefix(pkg)}")
        assertTrue("short form not found after another service", SetupUtils.accessibilityEnabled(context))
    }

    /** The other half: it must not claim to be on when it isn't, or we'd never prompt. */
    @Test
    fun absent_and_empty_are_reported_off() {
        setEnabled(null)
        assertFalse("reported on while unset", SetupUtils.accessibilityEnabled(context))

        setEnabled("com.example.other/com.example.other.TheirService")
        assertFalse("reported on from someone else's service", SetupUtils.accessibilityEnabled(context))
    }

    /** A different service in our own package must not count as ours. */
    @Test
    fun sibling_class_in_our_package_is_not_mistaken_for_ours() {
        setEnabled("$pkg/$pkg.SomeOtherService")
        assertFalse("matched the wrong class in our own package", SetupUtils.accessibilityEnabled(context))
    }
}
