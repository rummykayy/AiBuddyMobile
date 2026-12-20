package com.buddy.mobile.ai.conversation

import com.buddy.mobile.connectivity.protocol.RobotCommandPayload
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import javax.inject.Inject
import javax.inject.Singleton

interface RobotCommandDispatcher {
    fun sendSafetyStopImmediate(robotId: String): Boolean
    suspend fun dispatchCommand(robotId: String, command: RobotCommandPayload): Result<Unit>
}

sealed interface LocalGenerationEvent {
    data class Token(val text: String) : LocalGenerationEvent
    data class Completed(val fullText: String) : LocalGenerationEvent
    data class Failed(val error: Throwable) : LocalGenerationEvent
}

interface LocalInferenceGateway {
    val isLocalModelReady: Boolean
    suspend fun generate(
        robotId: String,
        prompt: String,
        contextTurns: List<ConversationTurn>
    ): Result<String>

    fun generateStream(
        robotId: String,
        prompt: String,
        contextTurns: List<ConversationTurn>
    ): Flow<LocalGenerationEvent> = flow {
        generate(robotId, prompt, contextTurns).fold(
            onSuccess = { text ->
                if (text.isNotEmpty()) emit(LocalGenerationEvent.Token(text))
                emit(LocalGenerationEvent.Completed(text))
            },
            onFailure = { err -> emit(LocalGenerationEvent.Failed(err)) }
        )
    }

    fun cancelRobotGeneration(robotId: String)
}

interface CloudLiveAiGateway {
    suspend fun generate(
        robotId: String,
        prompt: String,
        contextTurns: List<ConversationTurn>
    ): Result<String>

    suspend fun streamVoice(
        robotId: String,
        prompt: String,
        contextTurns: List<ConversationTurn>,
        outboundPcm16Chunks: List<ByteArray>,
        onAudioPcm16Chunk: (ByteArray) -> Unit
    ): Result<String> = generate(robotId, prompt, contextTurns)

    fun cancelRobotGeneration(robotId: String)
}

interface NetworkStatusProvider {
    fun isOnline(): Boolean
}

interface CloudQuotaAuthorizer {
    suspend fun isAuthorizedAndQuotaAvailable(accountId: String): Boolean
}

interface Esp32OfflineFallbackGateway {
    suspend fun triggerOfflineFallback(robotId: String, prompt: String): Result<String>
}

interface QueryComplexityClassifier {
    fun classify(prompt: String, preferCloud: Boolean): QueryComplexity
}

@Singleton
class DefaultQueryComplexityClassifier @Inject constructor() : QueryComplexityClassifier {
    override fun classify(prompt: String, preferCloud: Boolean): QueryComplexity {
        if (preferCloud) return QueryComplexity.COMPLEX
        val trimmed = prompt.trim()
        val wordCount = trimmed.split(Regex("\\s+")).count { it.isNotBlank() }
        val lower = trimmed.lowercase()
        val hasComplexCue = COMPLEX_CUES.any { lower.contains(it) }
        return if (wordCount >= 18 || hasComplexCue) {
            QueryComplexity.COMPLEX
        } else {
            QueryComplexity.SIMPLE
        }
    }

    companion object {
        private val COMPLEX_CUES = listOf(
            "explain in detail",
            "compare",
            "analyze",
            "summarize",
            "step by step",
            "research",
            "code",
            "translate",
            "story"
        )
    }
}
