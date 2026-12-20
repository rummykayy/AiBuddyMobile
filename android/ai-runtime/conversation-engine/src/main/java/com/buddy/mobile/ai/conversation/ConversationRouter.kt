package com.buddy.mobile.ai.conversation

import com.buddy.mobile.core.common.AiExecutionMode
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import javax.inject.Inject
import javax.inject.Singleton

sealed interface ConversationStreamEvent {
    data class SentenceChunk(
        val robotId: String,
        val sentence: String,
        val chunkIndex: Int
    ) : ConversationStreamEvent

    data class Completed(val result: ConversationRouteResult) : ConversationStreamEvent
}

/**
 * Routes conversation inputs for a specific paired robot through the deterministic decision tree:
 * 1) Safety / Allowlisted Command (STOP bypasses all LLM queues immediately)
 * 2) Online? -> Simple (Local Qwen) vs Complex (Gemini Live if authorized & quota available)
 * 3) Fallback -> Local Qwen (true streaming tokens -> sentence chunks) -> ESP32-S3 Offline Fallback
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
        var finalResult: ConversationRouteResult? = null
        routeStreaming(input).collect { ev ->
            if (ev is ConversationStreamEvent.Completed) {
                finalResult = ev.result
            }
        }
        return finalResult ?: ConversationRouteResult.Failed(input.robotId, "Routing produced no completion")
    }

    fun routeStreaming(input: ConversationInput): Flow<ConversationStreamEvent> = flow {
        val robotId = input.robotId
        val session = robotManager.getSessionState(robotId)
        if (session == null) {
            emit(ConversationStreamEvent.Completed(ConversationRouteResult.Failed(robotId, "Robot '$robotId' is not paired")))
            return@flow
        }

        val prompt = input.text.trim()
        if (prompt.isEmpty()) {
            emit(ConversationStreamEvent.Completed(ConversationRouteResult.Failed(robotId, "Input text is empty")))
            return@flow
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
                emit(
                    ConversationStreamEvent.Completed(
                        ConversationRouteResult.SafetyCommandExecuted(
                            robotId = robotId,
                            action = parsedCommand.action,
                            bypassedLlmQueue = true,
                            dispatched = sent
                        )
                    )
                )
                return@flow
            } else {
                val dispatchResult = commandDispatcher.dispatchCommand(robotId, parsedCommand.payload)
                emit(
                    ConversationStreamEvent.Completed(
                        ConversationRouteResult.AllowlistedCommandExecuted(
                            robotId = robotId,
                            action = parsedCommand.action,
                            dispatched = dispatchResult.isSuccess
                        )
                    )
                )
                return@flow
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
                    if (reply.isNotBlank()) {
                        emit(ConversationStreamEvent.SentenceChunk(robotId, reply, 0))
                    }
                    emit(
                        ConversationStreamEvent.Completed(
                            ConversationRouteResult.AiReply(
                                robotId = robotId,
                                text = reply,
                                executionMode = AiExecutionMode.CLOUD_GEMINI_LIVE,
                                fallbackUsed = false
                            )
                        )
                    )
                    return@flow
                } else {
                    fallbackReason = cloudResult.exceptionOrNull()?.message ?: "Gemini Live unavailable"
                }
            } else {
                fallbackReason = "Cloud AI unauthorized or quota exhausted"
            }
        }

        // 3) Simple, offline, or cloud fallback -> Streaming Local Qwen -> Sentence chunks
        if (localInferenceGateway.isLocalModelReady) {
            val chunker = SentenceChunker()
            var chunkIndex = 0
            var streamedReply: String? = null
            var streamErr: Throwable? = null

            localInferenceGateway.generateStream(robotId, prompt, isolatedContext).collect { ev ->
                when (ev) {
                    is LocalGenerationEvent.Token -> {
                        val completedSentences = chunker.appendToken(ev.text)
                        for (sentence in completedSentences) {
                            emit(ConversationStreamEvent.SentenceChunk(robotId, sentence, chunkIndex++))
                        }
                    }
                    is LocalGenerationEvent.Completed -> {
                        streamedReply = ev.fullText
                        val tail = chunker.flush()
                        if (!tail.isNullOrBlank()) {
                            emit(ConversationStreamEvent.SentenceChunk(robotId, tail, chunkIndex++))
                        }
                    }
                    is LocalGenerationEvent.Failed -> {
                        streamErr = ev.error
                    }
                }
            }

            if (streamErr == null && streamedReply != null) {
                val reply = streamedReply!!
                recordTurnPair(robotId, prompt, reply, AiExecutionMode.LOCAL_QWEN)
                emit(
                    ConversationStreamEvent.Completed(
                        ConversationRouteResult.AiReply(
                            robotId = robotId,
                            text = reply,
                            executionMode = AiExecutionMode.LOCAL_QWEN,
                            fallbackUsed = fallbackReason != null,
                            fallbackReason = fallbackReason
                        )
                    )
                )
                return@flow
            } else {
                fallbackReason = streamErr?.message ?: "Local Qwen failed"
            }
        } else {
            fallbackReason = fallbackReason ?: "Local Qwen model not loaded"
        }

        // 4) Final fallback -> ESP32-S3 Offline Mode
        val esp32Result = esp32OfflineGateway.triggerOfflineFallback(robotId, prompt)
        val finalResult = esp32Result.fold(
            onSuccess = { reply ->
                recordTurnPair(robotId, prompt, reply, AiExecutionMode.ESP32_OFFLINE_FALLBACK)
                if (reply.isNotBlank()) {
                    emit(ConversationStreamEvent.SentenceChunk(robotId, reply, 0))
                }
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
        emit(ConversationStreamEvent.Completed(finalResult))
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
