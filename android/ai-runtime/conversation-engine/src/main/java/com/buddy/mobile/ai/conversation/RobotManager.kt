package com.buddy.mobile.ai.conversation

import com.buddy.mobile.core.common.AiExecutionMode
import com.buddy.mobile.core.common.BuddyLimits
import com.buddy.mobile.core.database.MemoryRepository
import com.buddy.mobile.core.database.PersistedRobotRecord
import com.buddy.mobile.core.database.PersistedTurnRecord
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Manages up to [BuddyLimits.MAX_PAIRED_ROBOTS] (5) paired Buddy robots with strictly isolated
 * session state, context history, and Room persistence via [MemoryRepository] (`BuddyDatabase`).
 */
@Singleton
class RobotManager private constructor(
    private val memoryRepository: MemoryRepository?,
    private val persistenceScope: CoroutineScope
) {
    @Inject
    constructor(memoryRepository: MemoryRepository) : this(
        memoryRepository = memoryRepository,
        persistenceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    )

    constructor() : this(
        memoryRepository = null,
        persistenceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    )

    private val lock = Any()
    private val _robots = MutableStateFlow<Map<String, RobotSessionState>>(emptyMap())
    val robots: StateFlow<Map<String, RobotSessionState>> = _robots.asStateFlow()

    private val _activeRobotId = MutableStateFlow<String?>(null)
    val activeRobotId: StateFlow<String?> = _activeRobotId.asStateFlow()

    init {
        if (memoryRepository != null) {
            persistenceScope.launch {
                hydrateFromDatabase()
            }
        }
    }

    suspend fun hydrateFromDatabase() {
        val repo = memoryRepository ?: return
        val activeAcct = repo.getActiveAccountIdOrDefault("local")
        val accountsToLoad = listOf(activeAcct, "local").distinct()
        val loaded = linkedMapOf<String, RobotSessionState>()

        for (acct in accountsToLoad) {
            val robotsForAcct = repo.getPairedRobots(acct)
            for (r in robotsForAcct) {
                if (loaded.containsKey(r.robotId) || loaded.size >= BuddyLimits.MAX_PAIRED_ROBOTS) continue
                val turns = repo.getRecentConversationTurns(r.accountId, r.robotId, limit = 24).map { t ->
                    ConversationTurn(
                        id = t.messageId,
                        robotId = t.robotId,
                        role = TurnRole.entries.firstOrNull { it.name == t.role } ?: TurnRole.USER,
                        text = t.text,
                        timestampMs = t.timestampMs,
                        executionMode = AiExecutionMode.entries.firstOrNull { it.name == t.executionMode }
                    )
                }
                loaded[r.robotId] = RobotSessionState(
                    robotId = r.robotId,
                    displayName = r.displayName,
                    accountId = r.accountId,
                    sessionId = r.sessionId,
                    memoryNamespace = RobotSessionState.buildNamespace(r.accountId, r.robotId),
                    connectionMode = RobotConnectionMode.DISCONNECTED,
                    activeAiMode = AiExecutionMode.entries.firstOrNull { it.name == r.aiMode }
                        ?: AiExecutionMode.LOCAL_QWEN,
                    preferredAudioSource = r.preferredAudioSource,
                    preferredAudioSink = r.preferredAudioSink,
                    contextTurns = turns
                )
            }
        }

        if (loaded.isNotEmpty()) {
            synchronized(lock) {
                val merged = LinkedHashMap(loaded)
                for ((id, liveState) in _robots.value) {
                    if (merged.size < BuddyLimits.MAX_PAIRED_ROBOTS || merged.containsKey(id)) {
                        merged[id] = liveState
                    }
                }
                _robots.value = merged
                if (_activeRobotId.value == null) {
                    _activeRobotId.value = merged.keys.firstOrNull()
                }
            }
        }
    }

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

        val result = synchronized(lock) {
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

        result.getOrNull()?.let { persistRobotAsync(it) }
        return result
    }

    fun unpairRobot(robotId: String): Boolean {
        val removed = synchronized(lock) {
            val current = _robots.value
            val target = current[robotId] ?: return@synchronized null
            val next = current - robotId
            _robots.value = next
            if (_activeRobotId.value == robotId) {
                _activeRobotId.value = next.keys.firstOrNull()
            }
            target
        } ?: return false

        memoryRepository?.let { repo ->
            persistenceScope.launch {
                runCatching { repo.deletePairedRobot(removed.accountId, removed.robotId) }
            }
        }
        return true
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
        val persistedPair = synchronized(lock) {
            val current = _robots.value[robotId]
                ?: return@synchronized Result.failure<Pair<RobotSessionState, ConversationTurn>>(
                    IllegalArgumentException("Unknown paired robot: $robotId")
                )

            val turn = ConversationTurn(
                id = UUID.randomUUID().toString(),
                robotId = robotId,
                role = role,
                text = text,
                timestampMs = timestampMs,
                executionMode = executionMode
            )
            val updatedTurns = (current.contextTurns + turn).takeLast(maxRetainedTurns)
            val updatedSession = current.copy(contextTurns = updatedTurns)
            _robots.value = _robots.value + (robotId to updatedSession)
            Result.success(updatedSession to turn)
        }

        val (session, turn) = persistedPair.getOrElse { return Result.failure(it) }
        memoryRepository?.let { repo ->
            persistenceScope.launch {
                runCatching {
                    repo.saveConversationTurn(
                        PersistedTurnRecord(
                            messageId = turn.id,
                            robotId = session.robotId,
                            accountId = session.accountId,
                            sessionId = session.sessionId,
                            role = turn.role.name,
                            text = turn.text,
                            executionMode = (turn.executionMode ?: session.activeAiMode).name,
                            timestampMs = turn.timestampMs
                        )
                    )
                }
            }
        }
        return Result.success(Unit)
    }

    fun clearContext(robotId: String) {
        val clearedSession = synchronized(lock) {
            val current = _robots.value[robotId] ?: return@synchronized null
            _robots.value = _robots.value + (robotId to current.copy(contextTurns = emptyList()))
            current
        } ?: return

        memoryRepository?.let { repo ->
            persistenceScope.launch {
                runCatching { repo.clearConversationHistory(clearedSession.accountId, clearedSession.robotId) }
            }
        }
    }

    fun updateConnectionAndTelemetry(
        robotId: String,
        connectionMode: RobotConnectionMode? = null,
        batteryPercent: Int? = null,
        wifiRssi: Int? = null,
        safetyStopActive: Boolean? = null,
        activeAiMode: AiExecutionMode? = null,
        motorPwmReady: Boolean? = null
    ) {
        var updatedSession: RobotSessionState? = null
        _robots.update { currentMap ->
            val existing = currentMap[robotId] ?: return@update currentMap
            val updated = existing.copy(
                connectionMode = connectionMode ?: existing.connectionMode,
                batteryPercent = batteryPercent ?: existing.batteryPercent,
                wifiRssi = wifiRssi ?: existing.wifiRssi,
                safetyStopActive = safetyStopActive ?: existing.safetyStopActive,
                motorPwmReady = motorPwmReady ?: existing.motorPwmReady,
                activeAiMode = activeAiMode ?: existing.activeAiMode
            )
            updatedSession = updated
            currentMap + (robotId to updated)
        }
        if (activeAiMode != null) {
            updatedSession?.let { persistRobotAsync(it) }
        }
    }

    fun updateAudioPreferences(robotId: String, source: String, sink: String) {
        var updatedSession: RobotSessionState? = null
        _robots.update { currentMap ->
            val existing = currentMap[robotId] ?: return@update currentMap
            val updated = existing.copy(
                preferredAudioSource = source,
                preferredAudioSink = sink
            )
            updatedSession = updated
            currentMap + (robotId to updated)
        }
        updatedSession?.let { persistRobotAsync(it) }
    }

    private fun persistRobotAsync(state: RobotSessionState) {
        val repo = memoryRepository ?: return
        persistenceScope.launch {
            runCatching {
                repo.upsertPairedRobot(
                    PersistedRobotRecord(
                        robotId = state.robotId,
                        displayName = state.displayName,
                        accountId = state.accountId,
                        sessionId = state.sessionId,
                        aiMode = state.activeAiMode.name,
                        preferredAudioSource = state.preferredAudioSource,
                        preferredAudioSink = state.preferredAudioSink,
                        lastSeenEpochMs = System.currentTimeMillis()
                    )
                )
            }
        }
    }
}
