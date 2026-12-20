package com.arm.aichat.internal

import android.content.Context
import android.util.Log
import com.arm.aichat.InferenceEngine
import com.arm.aichat.UnsupportedArchitectureException
import com.arm.aichat.internal.InferenceEngineImpl.Companion.getInstance
import dalvik.annotation.optimization.FastNative
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException

/**
 * JNI wrapper for the llama.cpp library providing Android-friendly access to large language models.
 *
 * This class implements a singleton pattern for managing the lifecycle of a single LLM instance.
 * All operations are executed on a dedicated single-threaded dispatcher to ensure thread safety
 * with the underlying C++ native code.
 *
 * The typical usage flow is:
 * 1. Get instance via [getInstance]
 * 2. Load a model with [loadModel]
 * 3. Send prompts with [sendUserPrompt]
 * 4. Generate responses as token streams
 * 5. Perform [cleanUp] when done with a model
 * 6. Properly [destroy] when completely done
 *
 * State transitions are managed automatically and validated at each operation.
 *
 * @see ai_chat.cpp for the native implementation details
 */
internal class InferenceEngineImpl private constructor(
    private val nativeLibDir: String
) : InferenceEngine {

    companion object {
        private val TAG = InferenceEngineImpl::class.java.simpleName

        /**
         * Inference timings, on their own tag so a run can be pulled with
         * `adb logcat -s AiChatPerf` without the rest of the engine's chatter.
         *
         * Prefill and decode are measured apart because they scale differently: prefill runs the
         * whole prompt through in batches, decode runs one token at a time, and a token of each
         * costs nothing like the other. The system prompt is timed apart from the user turn for
         * the same reason the native layer counts them apart -- see ai_chat.cpp.
         */
        private const val PERF_TAG = "AiChatPerf"

        private fun perfRate(tokens: Int, nanos: Long): String =
            if (nanos <= 0L || tokens <= 0) "n/a"
            else "%.1f tok/s".format(tokens * 1_000_000_000.0 / nanos)

        private fun perfMs(nanos: Long): Long = nanos / 1_000_000

        @Volatile
        private var instance: InferenceEngine? = null

        /**
         * Create or obtain [InferenceEngineImpl]'s single instance.
         *
         * @param Context for obtaining native library directory
         * @throws IllegalArgumentException if native library path is invalid
         * @throws UnsatisfiedLinkError if library failed to load
         */
        internal fun getInstance(context: Context) =
            instance ?: synchronized(this) {
                val nativeLibDir = context.applicationInfo.nativeLibraryDir
                require(nativeLibDir.isNotBlank()) { "Expected a valid native library path!" }

                try {
                    Log.i(TAG, "Instantiating InferenceEngineImpl,,,")
                    InferenceEngineImpl(nativeLibDir).also { instance = it }
                } catch (e: UnsatisfiedLinkError) {
                    Log.e(TAG, "Failed to load native library from $nativeLibDir", e)
                    throw e
                }
            }
    }

    /**
     * JNI methods
     * @see ai_chat.cpp
     */
    @FastNative
    private external fun init(nativeLibDir: String)

    @FastNative
    private external fun load(modelPath: String): Int

    @FastNative
    private external fun prepare(): Int

    @FastNative
    private external fun systemInfo(): String

    @FastNative
    private external fun benchModel(pp: Int, tg: Int, pl: Int, nr: Int): String

    @FastNative
    private external fun processSystemPrompt(systemPrompt: String): Int

    @FastNative
    private external fun processUserPrompt(userPrompt: String, predictLength: Int): Int

    @FastNative
    private external fun generateNextToken(): String?

    @FastNative
    /** Token count of the most recent system-prompt prefill. See [PERF_TAG]. */
    private external fun rebuildContext(): Int

    /** 0 if a snapshot of this system prompt was restored, nonzero if there is none. */
    private external fun restoreSystemPromptSnapshot(systemPrompt: String): Int

    private external fun lastSystemPromptTokenCount(): Int

    /** Token count of the most recent user-prompt prefill. See [PERF_TAG]. */
    private external fun lastUserPromptTokenCount(): Int


    private external fun unload()

    @FastNative
    private external fun shutdown()

    private val _state =
        MutableStateFlow<InferenceEngine.State>(InferenceEngine.State.Uninitialized)
    override val state: StateFlow<InferenceEngine.State> = _state.asStateFlow()

    private var _readyForSystemPrompt = false
    @Volatile
    private var _cancelGeneration = false

    /**
     * Single-threaded coroutine dispatcher & scope for LLama asynchronous operations
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    private val llamaDispatcher = Dispatchers.IO.limitedParallelism(1)
    private val llamaScope = CoroutineScope(llamaDispatcher + SupervisorJob())

    init {
        llamaScope.launch {
            try {
                check(_state.value is InferenceEngine.State.Uninitialized) {
                    "Cannot load native library in ${_state.value.javaClass.simpleName}!"
                }
                _state.value = InferenceEngine.State.Initializing
                Log.i(TAG, "Loading native library...")
                System.loadLibrary("ai-chat")
                init(nativeLibDir)
                _state.value = InferenceEngine.State.Initialized
                Log.i(TAG, "Native library loaded! System info: \n${systemInfo()}")

            } catch (e: Exception) {
                Log.e(TAG, "Failed to load native library", e)
                throw e
            }
        }
    }

    /**
     * Load the LLM
     */
    override suspend fun loadModel(pathToModel: String) =
        withContext(llamaDispatcher) {
            check(_state.value is InferenceEngine.State.Initialized) {
                "Cannot load model in ${_state.value.javaClass.simpleName}!"
            }

            try {
                Log.i(TAG, "Checking access to model file... \n$pathToModel")
                File(pathToModel).let {
                    require(it.exists()) { "File not found" }
                    require(it.isFile) { "Not a valid file" }
                    require(it.canRead()) { "Cannot read file" }
                }

                Log.i(TAG, "Loading model... \n$pathToModel")
                _readyForSystemPrompt = false
                _state.value = InferenceEngine.State.LoadingModel
                val tLoad0 = System.nanoTime()
                load(pathToModel).let {
                    // TODO-han.yin: find a better way to pass other error codes
                    if (it != 0) throw UnsupportedArchitectureException()
                }
                prepare().let {
                    if (it != 0) throw IOException("Failed to prepare resources")
                }
                Log.i(TAG, "Model loaded!")
                Log.i(PERF_TAG, "load=${perfMs(System.nanoTime() - tLoad0)}ms model=${File(pathToModel).name}")
                _readyForSystemPrompt = true

                _cancelGeneration = false
                _state.value = InferenceEngine.State.ModelReady
            } catch (e: Exception) {
                Log.e(TAG, (e.message ?: "Error loading model") + "\n" + pathToModel, e)
                _state.value = InferenceEngine.State.Error(e)
                throw e
            }
        }

    /**
     * Process the plain text system prompt
     *
     * TODO-han.yin: return error code if system prompt not correct processed?
     */
    override suspend fun setSystemPrompt(prompt: String) =
        withContext(llamaDispatcher) {
            require(prompt.isNotBlank()) { "Cannot process empty system prompt!" }
            check(_readyForSystemPrompt) { "System prompt must be set ** RIGHT AFTER ** model loaded!" }
            check(_state.value is InferenceEngine.State.ModelReady) {
                "Cannot process system prompt in ${_state.value.javaClass.simpleName}!"
            }

            Log.i(TAG, "Sending system prompt...")
            _readyForSystemPrompt = false
            _state.value = InferenceEngine.State.ProcessingSystemPrompt
            val tSys0 = System.nanoTime()
            processSystemPrompt(prompt).let { result ->
                if (result != 0) {
                    RuntimeException("Failed to process system prompt: $result").also {
                        _state.value = InferenceEngine.State.Error(it)
                        throw it
                    }
                }
            }
            val sysNanos = System.nanoTime() - tSys0
            val sysTokens = lastSystemPromptTokenCount()
            Log.i(TAG, "System prompt processed! Awaiting user prompt...")
            Log.i(
                PERF_TAG,
                "sysPrefill=${perfMs(sysNanos)}ms tokens=$sysTokens (${perfRate(sysTokens, sysNanos)})",
            )
            _state.value = InferenceEngine.State.ModelReady
        }

    /**
     * Send plain text user prompt to LLM, which starts generating tokens in a [Flow]
     */
    override fun sendUserPrompt(
        message: String,
        predictLength: Int,
    ): Flow<String> = flow {
        require(message.isNotEmpty()) { "User prompt discarded due to being empty!" }
        check(_state.value is InferenceEngine.State.ModelReady) {
            "User prompt discarded due to: ${_state.value.javaClass.simpleName}"
        }

        try {
            Log.i(TAG, "Sending user prompt...")
            _readyForSystemPrompt = false
            _state.value = InferenceEngine.State.ProcessingUserPrompt

            val tPrefill0 = System.nanoTime()
            processUserPrompt(message, predictLength).let { result ->
                if (result != 0) {
                    Log.e(TAG, "Failed to process user prompt: $result")
                    return@flow
                }
            }
            val prefillNanos = System.nanoTime() - tPrefill0
            val promptTokens = lastUserPromptTokenCount()

            Log.i(TAG, "User prompt processed. Generating assistant prompt...")
            _state.value = InferenceEngine.State.Generating
            // Only the native call is timed, not the emit: the collector runs on another
            // dispatcher (see flowOn below), so including the handoff would charge downstream UI
            // work to decode. `genTokens` counts native steps, including the empty strings a
            // multi-byte UTF-8 character is assembled from, because each of those is still a
            // decode step -- it is not a count of the characters the user ends up seeing.
            var decodeNanos = 0L
            var genTokens = 0
            var firstTokenNanos = 0L
            while (!_cancelGeneration) {
                val tTok0 = System.nanoTime()
                val token = generateNextToken()
                decodeNanos += System.nanoTime() - tTok0
                if (token == null) break
                genTokens++
                if (firstTokenNanos == 0L) firstTokenNanos = decodeNanos
                if (token.isNotEmpty()) emit(token)
            }
            Log.i(
                PERF_TAG,
                "prefill=${perfMs(prefillNanos)}ms tokens=$promptTokens " +
                    "(${perfRate(promptTokens, prefillNanos)}) | " +
                    "decode=${perfMs(decodeNanos)}ms tokens=$genTokens " +
                    "(${perfRate(genTokens, decodeNanos)}) firstTok=${perfMs(firstTokenNanos)}ms | " +
                    "prefillShare=${
                        if (prefillNanos + decodeNanos > 0L) {
                            "%.1f%%".format(100.0 * prefillNanos / (prefillNanos + decodeNanos))
                        } else {
                            "n/a"
                        }
                    }",
            )
            if (_cancelGeneration) {
                Log.i(TAG, "Assistant generation aborted per requested.")
            } else {
                Log.i(TAG, "Assistant generation complete. Awaiting user prompt...")
            }
            _state.value = InferenceEngine.State.ModelReady
        } catch (e: CancellationException) {
            Log.i(TAG, "Assistant generation's flow collection cancelled.")
            _state.value = InferenceEngine.State.ModelReady
            throw e
        } catch (e: Exception) {
            Log.e(TAG, "Error during generation!", e)
            _state.value = InferenceEngine.State.Error(e)
            throw e
        }
    }.flowOn(llamaDispatcher)

    /**
     * Benchmark the model
     */
    override suspend fun bench(pp: Int, tg: Int, pl: Int, nr: Int): String =
        withContext(llamaDispatcher) {
            check(_state.value is InferenceEngine.State.ModelReady) {
                "Benchmark request discarded due to: $state"
            }
            Log.i(TAG, "Start benchmark (pp: $pp, tg: $tg, pl: $pl, nr: $nr)")
            _readyForSystemPrompt = false   // Just to be safe
            _state.value = InferenceEngine.State.Benchmarking
            benchModel(pp, tg, pl, nr).also {
                _state.value = InferenceEngine.State.ModelReady
            }
        }

    override suspend fun restoreSystemPrompt(systemPrompt: String): Boolean =
        withContext(llamaDispatcher) {
            if (_state.value !is InferenceEngine.State.ModelReady) return@withContext false
            val t0 = System.nanoTime()
            val restored = restoreSystemPromptSnapshot(systemPrompt) == 0
            if (restored) {
                Log.i(
                    PERF_TAG,
                    "restore=${perfMs(System.nanoTime() - t0)}ms tokens=${lastSystemPromptTokenCount()} (system prompt snapshot)",
                )
                // Exactly where setSystemPrompt would have left things.
                _cancelGeneration = false
                _readyForSystemPrompt = false
            }
            restored
        }

    /**
     * Unloads the model and frees resources, or reset error states
     */
    /**
     * Throw away the context and the sampler and build them again around the resident weights, so
     * the caller may go on to [setSystemPrompt] as if it had just loaded the model.
     */
    override suspend fun resetForNewConversation(): Boolean =
        withContext(llamaDispatcher) {
            check(_state.value is InferenceEngine.State.ModelReady) {
                "Cannot reset in ${_state.value.javaClass.simpleName}!"
            }
            val t0 = System.nanoTime()
            val ok = rebuildContext() == 0
            if (ok) {
                Log.i(PERF_TAG, "rebuild=${perfMs(System.nanoTime() - t0)}ms (weights kept)")
            } else {
                Log.w(TAG, "Context rebuild failed; caller must reload the model.")
            }
            // Only a rebuild that worked leaves the engine able to take a system prompt. After a
            // failure the context is gone, so the caller has to go through loadModel again.
            _cancelGeneration = false
            _readyForSystemPrompt = ok
            ok
        }

    override fun cleanUp() {
        _cancelGeneration = true
        runBlocking(llamaDispatcher) {
            when (val state = _state.value) {
                is InferenceEngine.State.ModelReady -> {
                    Log.i(TAG, "Unloading model and free resources...")
                    _readyForSystemPrompt = false
                    _state.value = InferenceEngine.State.UnloadingModel

                    unload()

                    _state.value = InferenceEngine.State.Initialized
                    Log.i(TAG, "Model unloaded!")
                    Unit
                }

                is InferenceEngine.State.Error -> {
                    Log.i(TAG, "Resetting error states...")
                    _state.value = InferenceEngine.State.Initialized
                    Log.i(TAG, "States reset!")
                    Unit
                }

                else -> throw IllegalStateException("Cannot unload model in ${state.javaClass.simpleName}")
            }
        }
    }

    /**
     * Cancel all ongoing coroutines and free GGML backends
     */
    override fun destroy() {
        _cancelGeneration = true
        runBlocking(llamaDispatcher) {
            _readyForSystemPrompt = false
            when(_state.value) {
                is InferenceEngine.State.Uninitialized -> {}
                is InferenceEngine.State.Initialized -> shutdown()
                else -> { unload(); shutdown() }
            }
        }
        llamaScope.cancel()
    }
}
