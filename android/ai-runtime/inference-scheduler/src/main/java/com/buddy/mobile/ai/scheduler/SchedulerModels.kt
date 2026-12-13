package com.buddy.mobile.ai.scheduler

import com.buddy.mobile.ai.inference.InferenceRequest

/**
 * Scheduling priority for local LLM generation.
 * Note: Motor safety STOP commands MUST bypass [InferenceScheduler] entirely.
 */
enum class InferencePriority(val weight: Int) {
    LOW(0),
    NORMAL(1),
    HIGH(2)
}

/**
 * Request submitted to [InferenceScheduler] for serialized local execution.
 */
data class ScheduledInferenceRequest(
    val requestId: String,
    val robotId: String,
    val prompt: String,
    val maxTokens: Int = InferenceRequest.DEFAULT_MAX_TOKENS,
    val priority: InferencePriority = InferencePriority.NORMAL
) {
    init {
        require(requestId.isNotBlank()) { "requestId must not be blank" }
        require(robotId.isNotBlank()) { "robotId must not be blank" }
        require(prompt.isNotBlank()) { "prompt must not be blank" }
        require(maxTokens > 0) { "maxTokens must be positive" }
    }
}

enum class RejectionReason {
    QUEUE_FULL,
    SCHEDULER_SHUTDOWN
}

/**
 * Events emitted by [InferenceScheduler.submitStreaming].
 */
sealed interface ScheduledInferenceEvent {
    val requestId: String
    val robotId: String

    data class Queued(
        override val requestId: String,
        override val robotId: String,
        val queuePosition: Int
    ) : ScheduledInferenceEvent

    data class Dispatched(
        override val requestId: String,
        override val robotId: String
    ) : ScheduledInferenceEvent

    data class Token(
        override val requestId: String,
        override val robotId: String,
        val text: String,
        val tokenIndex: Int
    ) : ScheduledInferenceEvent

    data class Completed(
        override val requestId: String,
        override val robotId: String,
        val fullText: String,
        val tokenCount: Int,
        val durationMs: Long,
        val cancelled: Boolean
    ) : ScheduledInferenceEvent

    data class Rejected(
        override val requestId: String,
        override val robotId: String,
        val reason: RejectionReason,
        val detail: String
    ) : ScheduledInferenceEvent

    data class Failed(
        override val requestId: String,
        override val robotId: String,
        val errorMessage: String
    ) : ScheduledInferenceEvent
}

/**
 * Observable snapshot of active and queued inference work across robots.
 */
data class SchedulerSnapshot(
    val activeRequestId: String? = null,
    val activeRobotId: String? = null,
    val totalQueued: Int = 0,
    val queuedByRobot: Map<String, Int> = emptyMap()
)

class SchedulerRejectedException(
    val reason: RejectionReason,
    message: String
) : IllegalStateException(message)
