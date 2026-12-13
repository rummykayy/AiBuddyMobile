package com.buddy.mobile.ai.conversation

import com.buddy.mobile.core.common.AiExecutionMode
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Routes conversation inputs for a specific paired robot through the deterministic decision tree:
 * 1) Safety / Allowlisted Command (STOP bypasses all LLM queues immediately)
 * 2) Online? -> Simple (Local Qwen) vs Complex (Gemini Live if authorized & quota available)
 * 3) Fallback -> Local Qwen -> ESP32-S3 Offline Fallback
 */
@Singleton
class ConversationRouter @Inject constructor(
    private val robotManager: RobotManager,
    private val commandParser: SafetyAndAllowlistCommandParser,
    private val commandDispatcher: RobotCommandDispatcher,
    private val localInferenceGateway: LocalInferenceGateway,
    private val cloudLiveGateway: CloudLiveAiGateway,
    private val networkStatusProvider: NetworkStatusProvider,
    private val cloudQuotaAuthorizer: CloudQuotaAuthorizer,
    private val complexityClassifier: QueryComplexityClassifier,
    private val esp32OfflineGateway: Esp32OfflineFallbackGateway
) {

    suspend fun route(input: ConversationInput): ConversationRouteResult {
        val robotId = input.robotId
        val session = robotManager.getSessionState(robotId)
            ?: return ConversationRouteResult.Failed(robotId, "Robot '$robotId' is not paired")

        val prompt = input.text.trim()
        if (prompt.isEmpty()) {
            return ConversationRouteResult.Failed(robotId, "Input text is empty")
        }

        // 1) Safety & Allowlisted Command check (never waits on LLM scheduler)
        val parsedCommand = commandParser.parse(prompt)
        if (parsedCommand != null) {
            if (parsedCommand.isSafetyCritical) {
                val sent = commandDispatcher.sendSafetyStopImmediate(robotId)
                localInferenceGateway.cancelRobotGeneration(robotId)
                cloudLiveGateway.cancelRobotGeneration(robotId)
                robotManager.updateConnectionAndTelemetry(
                    robotId = robotId,
                    safetyStopActive = true
                )
                return ConversationRouteResult.SafetyCommandExecuted(
                    robotId = robotId,
                    action = parsedCommand.action,
                    bypassedLlmQueue = true,
                    dispatched = sent
                )
            } else {
                val dispatchResult = commandDispatcher.dispatchCommand(robotId, parsedCommand.payload)
                return ConversationRouteResult.AllowlistedCommandExecuted(
                    robotId = robotId,
                    action = parsedCommand.action,
                    dispatched = dispatchResult.isSuccess
                )
            }
        }

        // Strictly read ONLY this robot's isolated context turns
        val isolatedContext = robotManager.getContextTurns(robotId)
        val online = networkStatusProvider.isOnline()
        val complexity = complexityClassifier.classify(prompt, input.preferCloud)

        var fallbackReason: String? = null

        // 2) Online + Complex -> Gemini Live if authorized & quota available
        if (online && complexity == QueryComplexity.COMPLEX) {
            val authorized = cloudQuotaAuthorizer.isAuthorizedAndQuotaAvailable(session.accountId)
            if (authorized) {
                val cloudResult = cloudLiveGateway.generate(robotId, prompt, isolatedContext)
                if (cloudResult.isSuccess) {
                    val reply = cloudResult.getOrThrow()
                    recordTurnPair(robotId, prompt, reply, AiExecutionMode.CLOUD_GEMINI_LIVE)
                    return ConversationRouteResult.AiReply(
                        robotId = robotId,
                        text = reply,
                        executionMode = AiExecutionMode.CLOUD_GEMINI_LIVE,
                        fallbackUsed = false
                    )
                } else {
                    fallbackReason = cloudResult.exceptionOrNull()?.message ?: "Gemini Live unavailable"
                }
            } else {
                fallbackReason = "Cloud AI unauthorized or quota exhausted"
            }
        }

        // 3) Simple, offline, or cloud fallback -> Local Qwen
        if (localInferenceGateway.isLocalModelReady) {
            val localResult = localInferenceGateway.generate(robotId, prompt, isolatedContext)
            if (localResult.isSuccess) {
                val reply = localResult.getOrThrow()
                recordTurnPair(robotId, prompt, reply, AiExecutionMode.LOCAL_QWEN)
                return ConversationRouteResult.AiReply(
                    robotId = robotId,
                    text = reply,
                    executionMode = AiExecutionMode.LOCAL_QWEN,
                    fallbackUsed = fallbackReason != null,
                    fallbackReason = fallbackReason
                )
            } else {
                fallbackReason = localResult.exceptionOrNull()?.message ?: "Local Qwen failed"
            }
        } else {
            fallbackReason = fallbackReason ?: "Local Qwen model not loaded"
        }

        // 4) Final fallback -> ESP32-S3 Offline Mode
        val esp32Result = esp32OfflineGateway.triggerOfflineFallback(robotId, prompt)
        return esp32Result.fold(
            onSuccess = { reply ->
                recordTurnPair(robotId, prompt, reply, AiExecutionMode.ESP32_OFFLINE_FALLBACK)
                ConversationRouteResult.AiReply(
                    robotId = robotId,
                    text = reply,
                    executionMode = AiExecutionMode.ESP32_OFFLINE_FALLBACK,
                    fallbackUsed = true,
                    fallbackReason = fallbackReason
                )
            },
            onFailure = { error ->
                ConversationRouteResult.Failed(
                    robotId = robotId,
                    errorMessage = error.message ?: fallbackReason ?: "All AI routes failed"
                )
            }
        )
    }

    /**
     * Cancels active AI generation for [robotId] (used on audio barge-in).
     */
    fun cancelActiveGeneration(robotId: String) {
        localInferenceGateway.cancelRobotGeneration(robotId)
        cloudLiveGateway.cancelRobotGeneration(robotId)
    }

    private fun recordTurnPair(
        robotId: String,
        userPrompt: String,
        assistantReply: String,
        mode: AiExecutionMode
    ) {
        robotManager.appendContextTurn(robotId, TurnRole.USER, userPrompt, mode)
        robotManager.appendContextTurn(robotId, TurnRole.ASSISTANT, assistantReply, mode)
        robotManager.updateConnectionAndTelemetry(robotId = robotId, activeAiMode = mode)
    }
}
