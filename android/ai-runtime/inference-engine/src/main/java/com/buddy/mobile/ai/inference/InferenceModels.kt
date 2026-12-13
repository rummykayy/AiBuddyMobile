package com.buddy.mobile.ai.inference

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/**
 * Metadata describing the currently loaded GGUF model and active llama.cpp runtime configuration.
 */
@Serializable
data class ModelInfo(
    val modelId: String,
    val modelPath: String,
    val description: String = "",
    val trainedContextSize: Int = 0,
    val activeContextSize: Int = 0,
    val modelSizeBytes: Long = 0L,
    val parameterCount: Long = 0L,
    val vocabSize: Int = 0,
    val backends: String = "CPU"
)

@Serializable
internal data class NativeModelInfoPayload(
    val description: String = "",
    @SerialName("n_ctx_train") val nCtxTrain: Int = 0,
    @SerialName("n_ctx_active") val nCtxActive: Int = 0,
    @SerialName("model_size_bytes") val modelSizeBytes: Long = 0L,
    @SerialName("n_params") val nParams: Long = 0L,
    @SerialName("vocab_size") val vocabSize: Int = 0,
    val backends: String = "CPU"
)

internal object ModelInfoParser {
    private val json = Json {
        ignoreUnknownKeys = true
        isLenient = true
    }

    fun parse(
        modelId: String,
        modelPath: String,
        rawJson: String,
        fallbackContextSize: Int = 0
    ): ModelInfo {
        val parsed = runCatching {
            json.decodeFromString<NativeModelInfoPayload>(rawJson)
        }.getOrNull()

        return if (parsed != null) {
            ModelInfo(
                modelId = modelId,
                modelPath = modelPath,
                description = parsed.description,
                trainedContextSize = parsed.nCtxTrain,
                activeContextSize = if (parsed.nCtxActive > 0) parsed.nCtxActive else fallbackContextSize,
                modelSizeBytes = parsed.modelSizeBytes,
                parameterCount = parsed.nParams,
                vocabSize = parsed.vocabSize,
                backends = parsed.backends.ifBlank { "CPU" }
            )
        } else {
            ModelInfo(
                modelId = modelId,
                modelPath = modelPath,
                activeContextSize = fallbackContextSize
            )
        }
    }
}

/**
 * Lifecycle state of [LocalInferenceEngine].
 */
sealed interface InferenceState {
    data object Unloaded : InferenceState
    data class Loading(val modelId: String, val modelPath: String) : InferenceState
    data class Ready(val modelInfo: ModelInfo) : InferenceState
    data class Generating(val requestId: String, val modelInfo: ModelInfo) : InferenceState
    data class Error(val message: String, val cause: Throwable? = null) : InferenceState
}

/**
 * Parameters for a single local generation turn.
 */
data class InferenceRequest(
    val requestId: String,
    val prompt: String,
    val maxTokens: Int = DEFAULT_MAX_TOKENS,
    val robotId: String = "default"
) {
    init {
        require(requestId.isNotBlank()) { "requestId must not be blank" }
        require(prompt.isNotBlank()) { "prompt must not be blank" }
        require(maxTokens > 0) { "maxTokens must be positive" }
    }

    companion object {
        const val DEFAULT_MAX_TOKENS: Int = 256
    }
}

/**
 * Streaming events emitted by [LocalInferenceEngine.generateStream].
 */
sealed interface InferenceTokenEvent {
    val requestId: String

    data class Started(
        override val requestId: String,
        val modelId: String,
        val startedAtMs: Long
    ) : InferenceTokenEvent

    data class Token(
        override val requestId: String,
        val text: String,
        val tokenIndex: Int
    ) : InferenceTokenEvent

    data class Completed(
        override val requestId: String,
        val fullText: String,
        val tokenCount: Int,
        val durationMs: Long,
        val cancelled: Boolean = false
    ) : InferenceTokenEvent

    data class Failed(
        override val requestId: String,
        val errorMessage: String,
        val cause: Throwable? = null
    ) : InferenceTokenEvent
}
