package com.arm.aichat.internal

import android.content.Context
import android.util.Log
import com.arm.aichat.InferenceEngine
import com.arm.aichat.InferenceOptions
import com.arm.aichat.ModelContextException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException

/** Owns one native model. The mutex also protects operations across suspended Flow emissions. */
internal class InferenceEngineImpl private constructor(nativeLibDir: String, private val storage: Boolean) : InferenceEngine {
    companion object {
        private const val TAG = "PocketAI.Engine"
        @Volatile private var instance: InferenceEngineImpl? = null

        internal fun getInstance(context: Context, storage: Boolean = false): InferenceEngine = synchronized(this) {
            val current = instance
            check(current == null || current.storage == storage) { "Backends must run in separate processes" }
            if (current != null) {
                check(!current.closing && !current.destroyed) { "Previous inference engine is closing; retry shortly" }
                current
            } else InferenceEngineImpl(context.applicationInfo.nativeLibraryDir, storage).also { instance = it }
        }
    }

    private external fun init(nativeLibDir: String)
    private external fun configureNative(
        threads: Int,
        contextSize: Int,
        batchSize: Int,
        gpuLayers: Int,
        preferCpuOutput: Boolean,
        temperature: Float,
        compact: Boolean,
    )
    private external fun load(modelPath: String): Int
    private external fun prepare(): Int
    private external fun nativeDiagnostics(): String
    private external fun isContextReadyNative(): Boolean
    private external fun countPromptTokensNative(userPrompt: String): Int
    private external fun promptCapacityNative(): Int
    private external fun tuneThreadsNative(maxThreads: Int): Int
    private external fun benchModel(pp: Int, tg: Int, pl: Int, nr: Int): String
    private external fun processSystemPrompt(systemPrompt: String): Int
    private external fun processUserPrompt(userPrompt: String, predictLength: Int): Int
    private external fun generateNextToken(): String?
    private external fun finishGeneration()
    private external fun requestCancel()
    private external fun resetCancellation()
    private external fun setThreadLimitNative(threads: Int)
    private external fun unload()
    private external fun shutdown()

    private val _state = MutableStateFlow<InferenceEngine.State>(InferenceEngine.State.Uninitialized)
    override val state: StateFlow<InferenceEngine.State> = _state.asStateFlow()
    @OptIn(ExperimentalCoroutinesApi::class)
    private val dispatcher = Dispatchers.IO.limitedParallelism(1)
    private val scope = CoroutineScope(dispatcher + SupervisorJob())
    private val mutex = Mutex()
    private val nativeControlLock = Any()
    @Volatile private var nativeLoaded = false
    @Volatile private var cancelled = false
    @Volatile private var destroyed = false
    @Volatile private var closing = false
    @Volatile private var thermalThreadLimit = 32
    private var modelLoaded = false

    private val initialization = scope.async {
        try {
            _state.value = InferenceEngine.State.Initializing
            System.loadLibrary(if (storage) "ai-chat-disk" else "ai-chat")
            init(nativeLibDir)
            synchronized(nativeControlLock) { nativeLoaded = true }
            setThreadLimitNative(thermalThreadLimit)
            _state.value = InferenceEngine.State.Initialized
            Log.i(TAG, "Native inference initialized")
        } catch (e: Throwable) {
            val error = IOException("Native inference initialization failed", e)
            _state.value = InferenceEngine.State.Error(error)
            throw error
        }
    }

    private suspend fun awaitInitialization() {
        check(!closing && !destroyed) { "Inference engine is closing or has been destroyed" }
        initialization.await()
    }

    override suspend fun configure(options: InferenceOptions): Unit = withContext<Unit>(dispatcher) {
        awaitInitialization()
        mutex.withLock {
            check(!closing && !destroyed) { "Inference engine is closing or has been destroyed" }
            check(!modelLoaded) { "Unload the model before changing inference options" }
            configureNative(
                options.threads,
                options.contextSize,
                options.batchSize,
                options.gpuLayers,
                options.preferCpuOutput,
                options.temperature,
                options.compact,
            )
            setThreadLimitNative(thermalThreadLimit)
            _state.value = InferenceEngine.State.Initialized
        }
    }

    override suspend fun diagnostics(): String = withContext(dispatcher) {
        awaitInitialization()
        mutex.withLock {
            check(!closing && !destroyed) { "Inference engine is closing or has been destroyed" }
            nativeDiagnostics()
        }
    }

    override suspend fun promptTokenCount(message: String): Int = withContext(dispatcher) {
        awaitInitialization()
        require(message.isNotBlank()) { "Message must not be empty" }
        mutex.withLock {
            check(!closing && !destroyed) { "Inference engine is closing or has been destroyed" }
            check(modelLoaded && _state.value is InferenceEngine.State.ModelReady) { "Model is not ready" }
            countPromptTokensNative(message).also {
                if (it < 0) throw IOException("Prompt tokenization failed")
            }
        }
    }

    override suspend fun promptCapacity(): Int = withContext(dispatcher) {
        awaitInitialization()
        mutex.withLock {
            check(!closing && !destroyed) { "Inference engine is closing or has been destroyed" }
            check(modelLoaded && _state.value is InferenceEngine.State.ModelReady) { "Model is not ready" }
            promptCapacityNative().also {
                if (it < 1) throw IOException("Prompt capacity is unavailable")
            }
        }
    }

    override suspend fun tuneThreads(maxThreads: Int): Int = withContext(dispatcher) {
        awaitInitialization()
        require(maxThreads in 1..32) { "Maximum thread count must be between 1 and 32" }
        mutex.withLock {
            check(!closing && !destroyed) { "Inference engine is closing or has been destroyed" }
            check(modelLoaded && _state.value is InferenceEngine.State.ModelReady) { "Model is not ready" }
            startOperation()
            _state.value = InferenceEngine.State.Benchmarking
            try {
                tuneThreadsNative(maxThreads).also {
                    if (it < 1) throw IOException("CPU thread auto-tune failed")
                }
            } finally {
                finishOperation()
            }
        }
    }

    override fun cancelGeneration() {
        cancelled = true
        synchronized(nativeControlLock) { if (nativeLoaded) requestCancel() }
    }

    override fun setThreadLimit(threads: Int) {
        require(threads in 1..32) { "Thread limit must be between 1 and 32" }
        thermalThreadLimit = threads
        synchronized(nativeControlLock) { if (nativeLoaded && !closing) setThreadLimitNative(threads) }
    }

    private fun finishOperation() {
        modelLoaded = isContextReadyNative()
        _state.value = if (modelLoaded) InferenceEngine.State.ModelReady
            else InferenceEngine.State.Error(IOException("Le moteur a épuisé ses replis. Recharge le modèle."))
    }

    private fun startOperation() {
        cancelled = false
        resetCancellation()
    }

    override suspend fun loadModel(pathToModel: String): Unit = withContext<Unit>(dispatcher) {
        awaitInitialization()
        mutex.withLock {
            check(!closing && !destroyed) { "Inference engine is closing or has been destroyed" }
            check(!modelLoaded) { "Unload the current model first" }
            val file = File(pathToModel)
            require(pathToModel.matches(Regex("fd:[0-9]+")) || (file.isFile && file.canRead())) { "The model file cannot be read" }
            startOperation()
            _state.value = InferenceEngine.State.LoadingModel
            try {
                val loadResult = load(pathToModel)
                if (loadResult != 0) {
                    if (cancelled) throw CancellationException("Model loading cancelled")
                    if (loadResult == 4 && storage) throw IOException("Lecture directe impossible avec cette source. Choisis le GGUF dans le stockage interne du téléphone.")
                    throw IOException("Impossible de lire les poids du GGUF : fichier incomplet, architecture non prise en charge ou mémoire insuffisante. Pour un GGUF fractionné, utilise une version en un seul fichier.")
                }
                currentCoroutineContext().ensureActive()
                if (cancelled) throw CancellationException("Model loading cancelled")
                val prepareResult = prepare()
                if (cancelled) throw CancellationException("Model preparation cancelled")
                if (prepareResult != 0) throw ModelContextException()
                currentCoroutineContext().ensureActive()
                if (cancelled) throw CancellationException("Model loading cancelled")
                modelLoaded = true
                _state.value = InferenceEngine.State.ModelReady
                Log.i(TAG, "Model ready")
            } catch (e: Throwable) {
                unload()
                modelLoaded = false
                _state.value = if (e is CancellationException) InferenceEngine.State.Initialized
                    else InferenceEngine.State.Error(asException(e))
                throw e
            }
        }
    }

    override suspend fun setSystemPrompt(systemPrompt: String): Unit = withContext<Unit>(dispatcher) {
        awaitInitialization()
        mutex.withLock {
            check(!closing && !destroyed) { "Inference engine is closing or has been destroyed" }
            require(systemPrompt.isNotBlank()) { "System prompt must not be empty" }
            check(modelLoaded && _state.value is InferenceEngine.State.ModelReady) { "Model is not ready" }
            startOperation()
            _state.value = InferenceEngine.State.ProcessingSystemPrompt
            try {
                val result = processSystemPrompt(systemPrompt)
                currentCoroutineContext().ensureActive()
                if (cancelled) throw CancellationException("Prompt processing cancelled")
                if (result != 0) throw IOException("System prompt processing failed ($result); reduce its size")
            } finally {
                finishOperation()
            }
        }
    }

    override fun sendUserPrompt(message: String, predictLength: Int): Flow<String> = flow {
        awaitInitialization()
        require(message.isNotBlank()) { "Message must not be empty" }
        require(predictLength in 1..32768) { "Generation limit must be between 1 and 32768 tokens" }
        mutex.withLock {
            check(!closing && !destroyed) { "Inference engine is closing or has been destroyed" }
            check(modelLoaded && _state.value is InferenceEngine.State.ModelReady) { "Model is not ready" }
            startOperation()
            try {
                _state.value = InferenceEngine.State.ProcessingUserPrompt
                val result = processUserPrompt(message, predictLength)
                currentCoroutineContext().ensureActive()
                if (cancelled) return@withLock
                if (result != 0) throw IOException("Prompt processing failed ($result); reduce its size or reset the conversation")
                _state.value = InferenceEngine.State.Generating
                while (!cancelled) {
                    currentCoroutineContext().ensureActive()
                    val token = generateNextToken() ?: break
                    if (token.isNotEmpty()) emit(token)
                }
            } catch (e: CancellationException) {
                cancelGeneration()
                throw e
            } finally {
                finishGeneration()
                finishOperation()
                Log.i(TAG, if (cancelled) "Generation cancelled" else "Generation finished")
            }
        }
    }.flowOn(dispatcher)

    override suspend fun bench(pp: Int, tg: Int, pl: Int, nr: Int): String = withContext(dispatcher) {
        awaitInitialization()
        require(pp in 1..32768 && tg in 1..4096 && pl == 1 && nr in 1..5) { "Benchmark requires one sequence and bounded token/repetition counts" }
        mutex.withLock {
            check(!closing && !destroyed) { "Inference engine is closing or has been destroyed" }
            check(modelLoaded && _state.value is InferenceEngine.State.ModelReady) { "Model is not ready" }
            startOperation()
            _state.value = InferenceEngine.State.Benchmarking
            try { benchModel(pp, tg, pl, nr) }
            finally { finishOperation() }
        }
    }

    override suspend fun cleanUp() {
        cancelGeneration()
        withContext(NonCancellable + dispatcher) {
            awaitInitialization()
            mutex.withLock {
                check(!closing && !destroyed) { "Inference engine is closing or has been destroyed" }
                _state.value = InferenceEngine.State.UnloadingModel
                unload()
                modelLoaded = false
                _state.value = InferenceEngine.State.Initialized
                Log.i(TAG, "Model unloaded")
            }
        }
    }

    override suspend fun destroy() {
        closing = true
        cancelGeneration()
        withContext(NonCancellable + dispatcher) {
            try { initialization.await() } catch (_: Exception) { }
            mutex.withLock {
                val loaded = synchronized(nativeControlLock) {
                    nativeLoaded.also { nativeLoaded = false }
                }
                if (!destroyed && loaded) {
                    unload()
                    shutdown()
                }
                modelLoaded = false
                destroyed = true
                _state.value = InferenceEngine.State.Uninitialized
                synchronized(Companion) { if (instance === this@InferenceEngineImpl) instance = null }
            }
        }
        scope.cancel()
    }

    private fun asException(error: Throwable): Exception =
        error as? Exception ?: IOException("Native inference failed", error)
}
