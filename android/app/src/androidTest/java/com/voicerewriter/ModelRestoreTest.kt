package com.voicerewriter

import android.content.Context
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Re-downloads the on-device models. Not a test of anything — a maintenance entry point, kept
 * here because instrumentation is the only way to reach the real download paths with the app's
 * own context. Run it through `tools/device-test/run.sh`, never through `connectedAndroidTest`:
 * Gradle's test task uninstalls the app when it finishes, and because the debug build shares
 * `applicationId com.voicerewriter` with the Play build, that wipes the real app's data
 * directory — settings, vocabulary, correction corpus and every downloaded model.
 */
@RunWith(AndroidJUnit4::class)
class ModelRestoreTest {

    private val context: Context
        get() = InstrumentationRegistry.getInstrumentation().targetContext

    @Test
    fun restore_all_models() {
        var last = -1
        listOf(ParakeetModelManager.ENGLISH, ParakeetModelManager.MULTILINGUAL).forEach { bundle ->
            if (bundle.isReady(context)) {
                println("RESTORE ${bundle.modelId}: already present, skipping")
            } else {
                println("RESTORE ${bundle.modelId}: downloading ${bundle.sizeLabel}")
                runBlocking {
                    bundle.download(context) {
                        val pct = (it * 100).toInt()
                        if (pct / 10 != last / 10) { println("RESTORE ${bundle.modelId} ${pct}%"); last = pct }
                    }
                }
                assertTrue("${bundle.modelId} not ready after download", bundle.isReady(context))
            }
            println("RESTORE ${bundle.modelId}: ready")
        }

        val llm = LlmModelManager.DEFAULT_MODEL
        if (LlmModelManager.isReady(context, llm)) {
            println("RESTORE $llm: already present, skipping")
        } else {
            println("RESTORE $llm: downloading")
            last = -1
            runBlocking {
                LlmModelManager.download(context, llm) {
                    val pct = (it * 100).toInt()
                    if (pct / 10 != last / 10) { println("RESTORE $llm ${pct}%"); last = pct }
                }
            }
            assertTrue("$llm not ready after download", LlmModelManager.isReady(context, llm))
        }
        println("RESTORE $llm: ready")
    }
}
