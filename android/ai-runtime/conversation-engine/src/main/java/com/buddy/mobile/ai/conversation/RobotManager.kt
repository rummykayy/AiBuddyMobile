package com.buddy.mobile.ai.conversation

import com.buddy.mobile.core.common.AiExecutionMode
import com.buddy.mobile.core.common.BuddyLimits
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Manages up to [BuddyLimits.MAX_PAIRED_ROBOTS] (5) paired Buddy robots with strictly isolated
 * session state, context history, and memory namespaces.
 */
@Singleton
class RobotManager @Inject constructor() {

    private val lock = Any()
    private val _robots = MutableStateFlow<Map<String, RobotSessionState>>(emptyMap())
    val robots: StateFlow<Map<String, RobotSessionState>> = _robots.asStateFlow()

    private val _activeRobotId = MutableStateFlow<String?>(null)
    val activeRobotId: StateFlow<String?> = _activeRobotId.asStateFlow()

    fun pairRobot(
        robotId: String,
        displayName: String,
        accountId: String = "local",
        sessionId: String = UUID.randomUUID().toString()
    ): Result<RobotSessionState> {
        if (robotId.isBlank()) {
            return Result.failure(IllegalArgumentException("robotId must not be blank"))
        }
        val sanitizedName = displayName.trim().ifBlank { robotId }

        return synchronized(lock) {
            val current = _robots.value
            val existing = current[robotId]
            if (existing == null && current.size >= BuddyLimits.MAX_PAIRED_ROBOTS) {
                return@synchronized Result.failure(
                    IllegalStateException(
                        "Maximum of ${BuddyLimits.MAX_PAIRED_ROBOTS} paired robots reached"
                    )
                )
            }

            val updatedState = existing?.copy(
                displayName = sanitizedName,
                accountId = accountId,
                memoryNamespace = RobotSessionState.buildNamespace(accountId, robotId)
            ) ?: RobotSessionState(
                robotId = robotId,
                displayName = sanitizedName,
                accountId = accountId,
                sessionId = sessionId,
                memoryNamespace = RobotSessionState.buildNamespace(accountId, robotId)
            )

            _robots.value = current + (robotId to updatedState)
            if (_activeRobotId.value == null) {
                _activeRobotId.value = robotId
            }
            Result.success(updatedState)
        }
    }

    fun unpairRobot(robotId: String): Boolean = synchronized(lock) {
        val current = _robots.value
        if (!current.containsKey(robotId)) return@synchronized false
        val next = current - robotId
        _robots.value = next
        if (_activeRobotId.value == robotId) {
            _activeRobotId.value = next.keys.firstOrNull()
        }
        true
    }

    fun selectActiveRobot(robotId: String): Result<RobotSessionState> = synchronized(lock) {
        val session = _robots.value[robotId]
            ?: return@synchronized Result.failure(IllegalArgumentException("Unknown paired robot: $robotId"))
        _activeRobotId.value = robotId
        Result.success(session)
    }

    fun getSessionState(robotId: String): RobotSessionState? = _robots.value[robotId]

    fun getContextTurns(robotId: String): List<ConversationTurn> =
        _robots.value[robotId]?.contextTurns?.filter { it.robotId == robotId }.orEmpty()

    fun appendContextTurn(
        robotId: String,
        role: TurnRole,
        text: String,
        executionMode: AiExecutionMode? = null,
        timestampMs: Long = System.currentTimeMillis(),
        maxRetainedTurns: Int = 24
    ): Result<Unit> {
        if (text.isBlank()) {
            return Result.failure(IllegalArgumentException("Turn text must not be blank"))
        }
        return synchronized(lock) {
            val current = _robots.value[robotId]
                ?: return@synchronized Result.failure(IllegalArgumentException("Unknown paired robot: $robotId"))

            val turn = ConversationTurn(
                id = UUID.randomUUID().toString(),
                robotId = robotId,
                role = role,
                text = text,
                timestampMs = timestampMs,
                executionMode = executionMode
            )
            val updatedTurns = (current.contextTurns + turn).takeLast(maxRetainedTurns)
            _robots.value = _robots.value + (robotId to current.copy(contextTurns = updatedTurns))
            Result.success(Unit)
        }
    }

    fun clearContext(robotId: String) {
        synchronized(lock) {
            val current = _robots.value[robotId] ?: return@synchronized
            _robots.value = _robots.value + (robotId to current.copy(contextTurns = emptyList()))
        }
    }

    fun updateConnectionAndTelemetry(
        robotId: String,
        connectionMode: RobotConnectionMode? = null,
        batteryPercent: Int? = null,
        wifiRssi: Int? = null,
        safetyStopActive: Boolean? = null,
        activeAiMode: AiExecutionMode? = null
    ) {
        _robots.update { currentMap ->
            val existing = currentMap[robotId] ?: return@update currentMap
            val updated = existing.copy(
                connectionMode = connectionMode ?: existing.connectionMode,
                batteryPercent = batteryPercent ?: existing.batteryPercent,
                wifiRssi = wifiRssi ?: existing.wifiRssi,
                safetyStopActive = safetyStopActive ?: existing.safetyStopActive,
                activeAiMode = activeAiMode ?: existing.activeAiMode
            )
            currentMap + (robotId to updated)
        }
    }

    fun updateAudioPreferences(robotId: String, source: String, sink: String) {
        _robots.update { currentMap ->
            val existing = currentMap[robotId] ?: return@update currentMap
            currentMap + (robotId to existing.copy(
                preferredAudioSource = source,
                preferredAudioSink = sink
            ))
        }
    }
}
