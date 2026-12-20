package com.voicerewriter

import android.content.Context
import android.util.Log
import com.voicerewriter.textproc.AppContext
import com.arm.aichat.AiChat
import com.arm.aichat.InferenceEngine
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.transform
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * On-device LLM rewrite via llama.cpp (vendored `:llm` / ARM aichat). Each rewrite
 * loads the model fresh, sets the system prompt, and streams tokens. Same role as
 * the cloud path in [RewriteEngine] — picked by the LLM provider.
 *
 * We reload per call on purpose: the native engine accumulates chat history, but a
 * rewrite must be independent of previous ones. A mutex serializes the lifecycle.
 */
object LocalLlmEngine {

    /** Shared with the engine's own timings so one logcat filter catches the whole stage. */
    private const val PERF_TAG = "AiChatPerf"

    private val mutex = Mutex()

    /** Which GGUF the resident engine holds, null when nothing is loaded. Guarded by [mutex]. */
    private var loadedPath: String? = null

    /** Cap output to roughly the input size so a looping model can't ramble. */
    private fun predictLengthFor(text: String): Int {
        val words = text.trim().split(Regex("\\s+")).count { it.isNotEmpty() }
        return (words * 2 + 48).coerceIn(48, 512)
    }

    /** Stream the rewrite for [prompt] applied to [text]. Mirrors RewriteEngine.streamWithPrompt. */
    fun streamWithPrompt(context: Context, settings: Settings, prompt: String, text: String): Flow<String> = flow {
        val file = LlmModelManager.modelFile(context, settings.model)
        if (!file.exists()) {
            throw IllegalStateException("On-device model not downloaded. Open Settings → On-device LLM → Download.")
        }
        val isFinetune = settings.model == LlmModelManager.FINETUNE_MODEL_ID
        val system: String
        val user: String
        if (isFinetune) {
            // The fine-tune was trained on its own SYSTEM (with /no_think) + per-app tone,
            // and a bare transcript as the user turn. Feed exactly that — anything else
            // (the lean prompt, a DICTATION_PROMPT prefix) is off-distribution.
            val category = AppContext.categoryFor(OpenWisprAccessibilityService.lastHostPackage, text).key
            system = RewriteEngine.buildFinetuneSystemPrompt(category)
            user = text
        } else {
            // Lean prompt + marker-free user turn: tiny models loop on the full guardrails.
            system = RewriteEngine.buildLocalSystemPrompt(settings)
            // Qwen3 has a reasoning mode on by default; "/no_think" disables it so we get
            // the answer directly instead of (capped) chain-of-thought.
            user = RewriteEngine.buildLocalUserContent(prompt, text) +
                if (settings.model.startsWith("qwen")) " /no_think" else ""
        }
        val engine = AiChat.getInferenceEngine(context.applicationContext)

        // The whole polish stage is timed here, and the engine logs its own prefill/decode split
        // on the AiChatPerf tag. Both are needed to read the result: this number minus the
        // engine's prefill+decode is what the per-call teardown and reload below actually costs,
        // which is the thing to know before optimizing anything inside inference.
        val tStage0 = System.nanoTime()
        var setupNanos = 0L

        var setupPath = "reload"

        mutex.withLock {
            val tSetup0 = System.nanoTime()
            awaitReady(engine)
            // Rewrites have to be independent of each other, which used to mean unloading and
            // reloading the model before every one. Measured on a Pixel, that cost 1.9-2.1s of a
            // 2.7s short polish, and only ~0.5s of it was prefilling the system prompt: the rest
            // was reading a 396MB GGUF back off flash for weights that cannot change. Keeping the
            // weights resident and rebuilding everything else around them buys that back.
            //
            // The weights are the whole cache key for the model. The system prompt (per-app tone,
            // polish level) has its own cache one level down: the state right after prefilling it
            // is kept, so a prompt seen before is restored in a few ms instead of rebuilding the
            // context and prefilling it again. Restoring gives the same cache a fresh prefill
            // does, plus a new sampler and chat history, so rewrites stay independent.
            val weightsReusable = loadedPath == file.absolutePath &&
                engine.state.value is InferenceEngine.State.ModelReady
            if (weightsReusable && engine.restoreSystemPrompt(system)) {
                setupPath = "snapshot"
            } else if (weightsReusable && engine.resetForNewConversation()) {
                setupPath = "warm"
            } else {
                if (engine.state.value is InferenceEngine.State.ModelReady) {
                    engine.cleanUp()
                    awaitInitialized(engine)
                }
                // A load that fails part-way must not leave the next call believing the weights
                // are resident.
                loadedPath = null
                engine.loadModel(file.absolutePath)
                loadedPath = file.absolutePath
            }
            // The rebuild and reload paths land here needing a system prompt, and this is what
            // clears the KV cache, the chat history and the sampler, so it is what makes the
            // rewrite independent. (A restored snapshot already did all three.)
            if (setupPath != "snapshot") engine.setSystemPrompt(system)
            setupNanos = System.nanoTime() - tSetup0
        }
        Log.i(PERF_TAG, "setup=${setupNanos / 1_000_000}ms path=$setupPath")

        Log.i("LocalLlmEngine", "model=${settings.model} userLen=${user.length} userTail='${user.takeLast(160)}'")
        // Suppress emission once the model starts repeating, but DON'T cancel the
        // upstream — cancelling surfaces as a CancellationException and the caller
        // would never see normal completion. Let generation finish (it's capped).
        val acc = StringBuilder()
        var stopped = false
        emitAll(
            engine.sendUserPrompt(user, predictLength = predictLengthFor(text))
                .transform { token ->
                    if (stopped) return@transform
                    acc.append(token)
                    if (acc.contains("<<<") || acc.contains("TEXT>>>") || RewriteEngine.looksRepeating(acc)) {
                        stopped = true
                    } else {
                        emit(token)
                    }
                }
        )
        Log.i("LocalLlmEngine", "raw='${acc.toString().take(240)}'")
        Log.i(
            PERF_TAG,
            "stage=${(System.nanoTime() - tStage0) / 1_000_000}ms " +
                "setup=${setupNanos / 1_000_000}ms path=$setupPath model=${settings.model} " +
                "inputWords=${text.trim().split(Regex("\\s+")).count { it.isNotEmpty() }} " +
                "cap=${predictLengthFor(text)} stoppedEarly=$stopped",
        )
    }

    /** Wait until the engine is idle (initialized or a model is ready). */
    private suspend fun awaitReady(engine: InferenceEngine) {
        val s = engine.state.first {
            it is InferenceEngine.State.Initialized ||
                it is InferenceEngine.State.ModelReady ||
                it is InferenceEngine.State.Error
        }
        if (s is InferenceEngine.State.Error) throw s.exception
    }

    private suspend fun awaitInitialized(engine: InferenceEngine) {
        val s = engine.state.first {
            it is InferenceEngine.State.Initialized || it is InferenceEngine.State.Error
        }
        if (s is InferenceEngine.State.Error) throw s.exception
    }
}
