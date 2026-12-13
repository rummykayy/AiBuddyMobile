package com.buddy.mobile.ai.conversation

import com.buddy.mobile.connectivity.protocol.RobotCommandPayload
import javax.inject.Inject
import javax.inject.Singleton

interface RobotCommandDispatcher {
    fun sendSafetyStopImmediate(robotId: String): Boolean
    suspend fun dispatchCommand(robotId: String, command: RobotCommandPayload): Result<Unit>
}

interface LocalInferenceGateway {
    val isLocalModelReady: Boolean
    suspend fun generate(
        robotId: String,
        prompt: String,
        contextTurns: List<ConversationTurn>
    ): Result<String>
    fun cancelRobotGeneration(robotId: String)
}

interface CloudLiveAiGateway {
    suspend fun generate(
        robotId: String,
        prompt: String,
        contextTurns: List<ConversationTurn>
    ): Result<String>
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
