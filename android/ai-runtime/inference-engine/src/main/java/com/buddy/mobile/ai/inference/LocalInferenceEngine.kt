package com.buddy.mobile.ai.inference

import com.buddy.mobile.llama.BuddyLlamaManager
import com.buddy.mobile.llama.TokenStreamCallback
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.buffer
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Local LLM inference contract for loading GGUF models and streaming generated tokens.
 */
interface LocalInferenceEngine {
    val state: StateFlow<InferenceState>
    val activeModelInfo: ModelInfo?

    suspend fun loadModel(
        modelId: String,
        modelPath: String,
        contextSize: Int,
        threads: Int
    ): Result<ModelInfo>

    suspend fun unloadModel()

    fun generateStream(request: InferenceRequest): Flow<InferenceTokenEvent>

    suspend fun generateResponse(request: InferenceRequest): Result<String>

    fun cancelGeneration(requestId: String? = null)

    suspend fun getNativeMemoryUsageBytes(): Long
}

/**
 * Abstraction over [BuddyLlamaManager] to decouple engine orchestration from JNI loading in tests.
 */
interface LlamaInferenceBackend {
    suspend fun loadModel(modelPath: String, contextSize: Int, threads: Int): Result<Long>
    suspend fun unloadActiveModel()
    suspend fun generateResponse(prompt: String, maxTokens: Int): Result<String>
    suspend fun generateStreaming(
        prompt: String,
        maxTokens: Int,
        callback: TokenStreamCallback
    ): Result<Int>
    suspend fun getModelInformation(): Result<String>
    suspend fun getNativeMemoryUsage(): Long
    fun requestStop()
    fun hasActiveModel(): Boolean
}

@Singleton
class BuddyLlamaRuntimeBackend @Inject constructor(
    private val llamaManager: BuddyLlamaManager
) : LlamaInferenceBackend {
    override suspend fun loadModel(modelPath: String, contextSize: Int, threads: Int): Result<Long> =
        llamaManager.loadModel(modelPath, contextSize, threads)

    override suspend fun unloadActiveModel() = llamaManager.unloadActiveModel()

    override suspend fun generateResponse(prompt: String, maxTokens: Int): Result<String> =
        llamaManager.generateResponse(prompt, maxTokens)

    override suspend fun generateStreaming(
        prompt: String,
        maxTokens: Int,
        callback: TokenStreamCallback
    ): Result<Int> = llamaManager.generateStreaming(prompt, maxTokens, callback)

    override suspend fun getModelInformation(): Result<String> = llamaManager.getModelInformation()

    override suspend fun getNativeMemoryUsage(): Long = llamaManager.getNativeMemoryUsage()

    override fun requestStop() = llamaManager.requestStop()

    override fun hasActiveModel(): Boolean = llamaManager.hasActiveModel()
}

/**
 * Single-active-model, thread-safe [LocalInferenceEngine] backed by [LlamaInferenceBackend].
 */
@Singleton
class LlamaLocalInferenceEngine @Inject constructor(
    private val backend: LlamaInferenceBackend
) : LocalInferenceEngine {

    private val engineMutex = Mutex()
    private val _state = MutableStateFlow<InferenceState>(InferenceState.Unloaded)
    override val state: StateFlow<InferenceState> = _state.asStateFlow()

    @Volatile
    private var currentModelInfo: ModelInfo? = null
    override val activeModelInfo: ModelInfo?
        get() = currentModelInfo

    private val activeRequestId = AtomicReference<String?>(null)
    private val activeCancelFlag = AtomicReference<AtomicBoolean?>(null)

    override suspend fun loadModel(
        modelId: String,
        modelPath: String,
        contextSize: Int,
        threads: Int
    ): Result<ModelInfo> {
        require(modelId.isNotBlank()) { "modelId must not be blank" }
        require(modelPath.isNotBlank()) { "modelPath must not be blank" }
        require(contextSize > 0) { "contextSize must be positive" }
        require(threads > 0) { "threads must be positive" }

        cancelGeneration(null)

        return engineMutex.withLock {
            _state.value = InferenceState.Loading(modelId = modelId, modelPath = modelPath)
            val loadResult = backend.loadModel(modelPath, contextSize, threads)
            loadResult.fold(
                onSuccess = {
                    val infoJson = backend.getModelInformation().getOrDefault("")
                    val info = ModelInfoParser.parse(
                        modelId = modelId,
                        modelPath = modelPath,
                        rawJson = infoJson,
                        fallbackContextSize = contextSize
                    )
                    currentModelInfo = info
                    _state.value = InferenceState.Ready(info)
                    Result.success(info)
                },
                onFailure = { error ->
                    currentModelInfo = null
                    _state.value = InferenceState.Error(
                        message = error.message ?: "Failed to load model $modelId",
                        cause = error
                    )
                    Result.failure(error)
                }
            )
        }
    }

    override suspend fun unloadModel() {
        cancelGeneration(null)
        engineMutex.withLock {
            backend.unloadActiveModel()
            currentModelInfo = null
            _state.value = InferenceState.Unloaded
        }
    }

    override fun generateStream(request: InferenceRequest): Flow<InferenceTokenEvent> = callbackFlow {
        engineMutex.lock()
        val model = currentModelInfo
        if (model == null || !backend.hasActiveModel()) {
            engineMutex.unlock()
            trySend(
                InferenceTokenEvent.Failed(
                    requestId = request.requestId,
                    errorMessage = "No active model loaded"
                )
            )
            close()
            return@callbackFlow
        }

        val cancelledFlag = AtomicBoolean(false)
        val completedNormally = AtomicBoolean(false)
        activeRequestId.set(request.requestId)
        activeCancelFlag.set(cancelledFlag)
        _state.value = InferenceState.Generating(requestId = request.requestId, modelInfo = model)

        val startTimeMs = System.currentTimeMillis()
        trySend(
            InferenceTokenEvent.Started(
                requestId = request.requestId,
                modelId = model.modelId,
                startedAtMs = startTimeMs
            )
        )

        val tokenCounter = AtomicInteger(0)
        val buffer = StringBuilder()

        var streamingJob: kotlinx.coroutines.Job? = null
        try {
            streamingJob = launch {
                val result = backend.generateStreaming(
                    prompt = request.prompt,
                    maxTokens = request.maxTokens,
                    callback = object : TokenStreamCallback {
                        override fun onToken(token: String) {
                            if (cancelledFlag.get()) return
                            val idx = tokenCounter.getAndIncrement()
                            synchronized(buffer) {
                                buffer.append(token)
                            }
                            trySend(
                                InferenceTokenEvent.Token(
                                    requestId = request.requestId,
                                    text = token,
                                    tokenIndex = idx
                                )
                            )
                        }

                        override fun onCompleted() {
                            if (completedNormally.compareAndSet(false, true)) {
                                val fullText = synchronized(buffer) { buffer.toString() }
                                val durationMs = (System.currentTimeMillis() - startTimeMs).coerceAtLeast(0L)
                                trySend(
                                    InferenceTokenEvent.Completed(
                                        requestId = request.requestId,
                                        fullText = fullText,
                                        tokenCount = tokenCounter.get(),
                                        durationMs = durationMs,
                                        cancelled = cancelledFlag.get()
                                    )
                                )
                                close()
                            }
                        }

                        override fun onError(errorMessage: String) {
                            if (completedNormally.compareAndSet(false, true)) {
                                trySend(
                                    InferenceTokenEvent.Failed(
                                        requestId = request.requestId,
                                        errorMessage = errorMessage
                                    )
                                )
                                close()
                            }
                        }
                    }
                )

                // Guard against a backend returning without invoking onCompleted/onError.
                if (completedNormally.compareAndSet(false, true)) {
                    result.fold(
                        onSuccess = {
                            val fullText = synchronized(buffer) { buffer.toString() }
                            val durationMs = (System.currentTimeMillis() - startTimeMs).coerceAtLeast(0L)
                            trySend(
                                InferenceTokenEvent.Completed(
                                    requestId = request.requestId,
                                    fullText = fullText,
                                    tokenCount = tokenCounter.get(),
                                    durationMs = durationMs,
                                    cancelled = cancelledFlag.get()
                                )
                            )
                        },
                        onFailure = { error ->
                            trySend(
                                InferenceTokenEvent.Failed(
                                    requestId = request.requestId,
                                    errorMessage = error.message ?: "Inference failed",
                                    cause = error
                                )
                            )
                        }
                    )
                    close()
                }
            }

            awaitClose {
                if (!completedNormally.get()) {
                    cancelledFlag.set(true)
                    backend.requestStop()
                }
            }
        } finally {
            withContext(NonCancellable) {
                if (!completedNormally.get()) {
                    cancelledFlag.set(true)
                    backend.requestStop()
                }
                streamingJob?.join()
                activeRequestId.compareAndSet(request.requestId, null)
                activeCancelFlag.compareAndSet(cancelledFlag, null)
                val loadedModel = currentModelInfo
                if (loadedModel != null && backend.hasActiveModel()) {
                    _state.value = InferenceState.Ready(loadedModel)
                } else {
                    _state.value = InferenceState.Unloaded
                }
                engineMutex.unlock()
            }
        }
    }.buffer(Channel.UNLIMITED)

    override suspend fun generateResponse(request: InferenceRequest): Result<String> {
        var finalOutput: String? = null
        var failure: Throwable? = null
        var cancelled = false

        generateStream(request).collect { event ->
            when (event) {
                is InferenceTokenEvent.Completed -> {
                    finalOutput = event.fullText
                    cancelled = event.cancelled
                }
                is InferenceTokenEvent.Failed -> {
                    failure = event.cause ?: IllegalStateException(event.errorMessage)
                }
                else -> Unit
            }
        }

        return when {
            failure != null -> Result.failure(failure!!)
            cancelled -> Result.failure(IllegalStateException("Generation cancelled for request=${request.requestId}"))
            finalOutput != null -> Result.success(finalOutput!!)
            else -> Result.failure(IllegalStateException("No completion event received for request=${request.requestId}"))
        }
    }

    override fun cancelGeneration(requestId: String?) {
        val current = activeRequestId.get() ?: return
        if (requestId == null || requestId == current) {
            activeCancelFlag.get()?.set(true)
            backend.requestStop()
        }
    }

    override suspend fun getNativeMemoryUsageBytes(): Long = backend.getNativeMemoryUsage()
}
