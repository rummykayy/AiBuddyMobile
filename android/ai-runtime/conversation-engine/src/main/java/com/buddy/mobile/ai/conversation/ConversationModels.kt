package com.buddy.mobile.ai.conversation

import com.buddy.mobile.core.common.AiExecutionMode
import com.buddy.mobile.core.common.AllowlistedRobotAction

enum class RobotConnectionMode {
    DISCONNECTED,
    BLE_BOOTSTRAP,
    WIFI_WEBSOCKET,
    ESP32_OFFLINE
}

enum class TurnRole {
    USER,
    ASSISTANT,
    SYSTEM
}

data class ConversationTurn(
    val id: String,
    val robotId: String,
    val role: TurnRole,
    val text: String,
    val timestampMs: Long,
    val executionMode: AiExecutionMode? = null
) {
    init {
        require(robotId.isNotBlank()) { "robotId must not be blank" }
        require(text.isNotBlank()) { "text must not be blank" }
    }
}

data class RobotSessionState(
    val robotId: String,
    val displayName: String,
    val accountId: String,
    val sessionId: String,
    val memoryNamespace: String,
    val connectionMode: RobotConnectionMode = RobotConnectionMode.DISCONNECTED,
    val batteryPercent: Int? = null,
    val wifiRssi: Int? = null,
    val safetyStopActive: Boolean = false,
    val motorPwmReady: Boolean? = null,
    val activeAiMode: AiExecutionMode = AiExecutionMode.LOCAL_QWEN,
    val preferredAudioSource: String = "ROBOT_MIC_WIFI",
    val preferredAudioSink: String = "ROBOT_SPEAKER_WIFI",
    val contextTurns: List<ConversationTurn> = emptyList()
) {
    init {
        require(robotId.isNotBlank()) { "robotId must not be blank" }
        require(memoryNamespace == buildNamespace(accountId, robotId)) {
            "memoryNamespace must remain strictly scoped to accountId + robotId"
        }
    }

    companion object {
        fun buildNamespace(accountId: String, robotId: String): String =
            "acct:${accountId.ifBlank { "local" }}/robot:$robotId"
    }
}

enum class QueryComplexity {
    SIMPLE,
    COMPLEX
}

data class ConversationInput(
    val robotId: String,
    val text: String,
    val preferCloud: Boolean = false
)

sealed interface ConversationRouteResult {
    val robotId: String

    data class SafetyCommandExecuted(
        override val robotId: String,
        val action: AllowlistedRobotAction,
        val bypassedLlmQueue: Boolean,
        val dispatched: Boolean
    ) : ConversationRouteResult

    data class AllowlistedCommandExecuted(
        override val robotId: String,
        val action: AllowlistedRobotAction,
        val dispatched: Boolean
    ) : ConversationRouteResult

    data class AiReply(
        override val robotId: String,
        val text: String,
        val executionMode: AiExecutionMode,
        val fallbackUsed: Boolean,
        val fallbackReason: String? = null
    ) : ConversationRouteResult

    data class Failed(
        override val robotId: String,
        val errorMessage: String
    ) : ConversationRouteResult
}
