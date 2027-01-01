package com.voicerewriter

import android.graphics.Color
import android.inputmethodservice.InputMethodService
import android.util.Log
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView

/**
 * The `spec-ime.md` Phase B spike. Debug builds only — see `src/debug/AndroidManifest.xml`.
 *
 * It exists to answer one question before anyone spends weeks on the refactor in that spec:
 *
 *   **does `commitText` land in the apps that defeat the accessibility service?**
 *
 * The whole case for the IME is that insertion stops being an inference about someone else's
 * view hierarchy and becomes an API call on a connection the system handed us. That claim is
 * cheap to test and expensive to assume, so it gets tested first.
 *
 * Deliberately not a keyboard. No letters, no dictation, no `DictationController`. Wiring it
 * to the pipeline is Phase B's job and depends on Phase A existing; this is a probe.
 *
 * ## How to run it
 *
 * ```
 * ./gradlew :app:installDebug
 * adb shell ime list -s                      # confirm it is visible
 * adb shell ime enable com.voicerewriter/.ImeSpikeService
 * adb shell ime set com.voicerewriter/.ImeSpikeService
 * adb logcat -s OW-IME-SPIKE
 * ```
 *
 * Then open each target app, tap its text field, and press **Probe** and **Commit**:
 *
 * | App | Why it is the test |
 * |---|---|
 * | ChatGPT | does not expose its composer to accessibility (email report; #103) |
 * | Samsung Notes | never reports a focused editable field (#87) |
 * | WeChat | #98 |
 *
 * Also worth a pass: a password field and a banking app's PIN pad, to see what they do with
 * a third-party IME. Expected is that they present their own keypad, which is fine — nobody
 * dictates a PIN — but we should know rather than guess.
 *
 * Restore your keyboard afterwards with `adb shell ime set <your.ime/.Service>`, or from
 * Settings → Language & input.
 *
 * ## Reading the result
 *
 * `commit=true` with the text visibly in the field is a pass. The interesting failure is
 * `commit=true` with nothing appearing, which would mean the app takes the connection and
 * discards the text — the one outcome that would sink the plan, and precisely what this
 * spike is for.
 */
class ImeSpikeService : InputMethodService() {

    private companion object {
        const val TAG = "OW-IME-SPIKE"
        const val SAMPLE = "openwispr ime spike reached this field. "
    }

    private var readout: TextView? = null

    override fun onCreateInputView(): View {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#FF2F231E"))
            setPadding(24, 24, 24, 24)
        }

        readout = TextView(this).apply {
            setTextColor(Color.parseColor("#FFFFFBF4"))
            textSize = 12f
            text = "no field yet"
        }
        root.addView(readout)

        fun button(label: String, onClick: () -> Unit) = Button(this).apply {
            text = label
            gravity = Gravity.CENTER
            setOnClickListener { onClick() }
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            )
        }

        root.addView(button("Probe connection") { show(probe()) })
        root.addView(button("Commit sample text") { show(commit(SAMPLE)) })
        root.addView(button("Commit over selection") { show(commitOverSelection()) })
        root.addView(
            button("Switch keyboard") {
                // Non-negotiable even in a spike: a keyboard with no letters and no way out
                // is a trap, and this one will be the active IME on a real phone.
                (getSystemService(INPUT_METHOD_SERVICE) as android.view.inputmethod.InputMethodManager)
                    .showInputMethodPicker()
            },
        )
        return root
    }

    override fun onStartInputView(info: EditorInfo?, restarting: Boolean) {
        super.onStartInputView(info, restarting)
        val desc = describe(info)
        Log.i(TAG, "onStartInputView $desc restarting=$restarting")
        show(desc)
    }

    /** What the host app tells us about the field, before we touch it. */
    private fun describe(info: EditorInfo?): String {
        if (info == null) return "editorInfo=null"
        // inputType in hex because the variation bits are what matter (password variants in
        // particular must later suppress history, corpus recording and LLM polish).
        return "pkg=${info.packageName} " +
            "inputType=0x${Integer.toHexString(info.inputType)} " +
            "fieldId=${info.fieldId} " +
            "imeOptions=0x${Integer.toHexString(info.imeOptions)}"
    }

    /**
     * Reads from the connection without changing anything. A live connection answers these;
     * a stub returns null, which is the distinction that matters in an app whose accessibility
     * tree exposes nothing.
     */
    private fun probe(): String {
        val ic = currentInputConnection ?: return "PROBE connection=null"
        val before = ic.getTextBeforeCursor(32, 0)
        val after = ic.getTextAfterCursor(32, 0)
        val selected = ic.getSelectedText(0)
        return "PROBE connection=live " +
            "before=${before?.let { "\"$it\"" } ?: "null"} " +
            "after=${after?.let { "\"$it\"" } ?: "null"} " +
            "selected=${selected?.let { "\"$it\"" } ?: "null"}"
    }

    private fun commit(text: String): String {
        val ic = currentInputConnection ?: return "COMMIT connection=null — nothing attempted"
        val ok = ic.commitText(text, 1)
        return "COMMIT returned=$ok — now LOOK AT THE FIELD. " +
            "true with no visible text is the failure that matters."
    }

    /**
     * Dictating over a selection should replace it, which is how the bubble behaves today and
     * what users expect. `commitText` already replaces the current selection, so this only
     * records whether the app reported one.
     */
    private fun commitOverSelection(): String {
        val ic = currentInputConnection ?: return "REPLACE connection=null"
        val selected = ic.getSelectedText(0)
        val ok = ic.commitText("[replaced]", 1)
        return "REPLACE had-selection=${selected != null} " +
            "selected=${selected?.let { "\"$it\"" } ?: "null"} returned=$ok"
    }

    private fun show(message: String) {
        Log.i(TAG, message)
        readout?.text = message
    }
}
