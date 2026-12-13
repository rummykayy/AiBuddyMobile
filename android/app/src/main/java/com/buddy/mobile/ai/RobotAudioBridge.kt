package com.buddy.mobile.ai

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.util.Log
import androidx.core.content.ContextCompat
import com.buddy.mobile.ai.audio.AudioFormatConfig
import com.buddy.mobile.ai.audio.AudioPipeline
import com.buddy.mobile.ai.audio.AudioPipelineEvent
import com.buddy.mobile.ai.audio.AudioRoutingConfig
import com.buddy.mobile.ai.audio.AudioSink
import com.buddy.mobile.ai.audio.AudioSource
import com.buddy.mobile.ai.conversation.ConversationInput
import com.buddy.mobile.ai.conversation.ConversationRouteResult
import com.buddy.mobile.ai.conversation.ConversationRouter
import com.buddy.mobile.ai.conversation.RobotConnectionMode
import com.buddy.mobile.ai.conversation.RobotManager
import com.buddy.mobile.connectivity.protocol.AudioEndPayload
import com.buddy.mobile.connectivity.protocol.AudioStartPayload
import com.buddy.mobile.connectivity.protocol.BuddyMessageTypes
import com.buddy.mobile.connectivity.protocol.ProtocolSerializer
import com.buddy.mobile.connectivity.protocol.RobotStatusPayload
import com.buddy.mobile.connectivity.websocket.BuddyWebSocketClient
import com.buddy.mobile.connectivity.websocket.WebSocketConnectionState
import com.buddy.mobile.core.common.BuddyRuntimeConfig
import com.buddy.mobile.core.common.BuddyTraceBus
import com.buddy.mobile.core.common.TraceCategory
import com.buddy.mobile.core.common.TraceLevel
import com.buddy.mobile.core.common.WakeWordCoordinator
import com.buddy.mobile.core.common.WakeWordDecision
import com.buddy.mobile.feature.settings.SettingsRepository
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Bridges [AudioPipeline] and [BuddyWebSocketClient] across the whole app lifecycle so:
 * - Outbound TTS [BinaryAudioFrame]s reach the ESP32-S3 speaker with `audio.start`/`audio.end`.
 * - Inbound ESP32-S3 I2S microphone frames reach [AudioPipeline.ingestRobotAudioFrame].
 * - Barge-in immediately flushes queued WebSocket speaker audio.
 * - Robot status envelopes update [RobotManager] telemetry.
 */
@Singleton
class RobotAudioBridge @Inject constructor(
    @ApplicationContext private val context: Context,
    private val audioPipeline: AudioPipeline,
    private val webSocketClient: BuddyWebSocketClient,
    private val robotManager: RobotManager,
    private val conversationRouter: ConversationRouter,
    private val settingsRepository: SettingsRepository
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val started = AtomicBoolean(false)
    private val inboundFrameCounter = AtomicLong(0L)

    @Volatile
    private var activeOutboundStreamId: String? = null

    @Volatile
    private var activeInboundMicStreamId: String? = null

    fun start() {
        if (!started.compareAndSet(false, true)) return

        // 1. Outbound robot speaker frames & barge-in -> WebSocket
        scope.launch {
            audioPipeline.events.collect { event ->
                when (event) {
                    is AudioPipelineEvent.OutboundRobotAudioFrame -> {
                        if (webSocketClient.connectionState.value == WebSocketConnectionState.CONNECTED) {
                            if (activeOutboundStreamId == null) {
                                val streamId = "tts-${event.robotId}-${System.currentTimeMillis()}"
                                activeOutboundStreamId = streamId
                                runCatching {
                                    Log.i("RobotAudioBridge", "AUDIO_START phone_to_robot stream=$streamId")
                                }
                                BuddyTraceBus.record(
                                    category = TraceCategory.AUDIO_SPK,
                                    title = "ESP32 Speaker TX start",
                                    detail = "stream=$streamId",
                                    robotId = event.robotId
                                )
                                val startPayload = ProtocolSerializer.encodePayload(
                                    AudioStartPayload(
                                        streamId = streamId,
                                        direction = "phone_to_robot"
                                    )
                                )
                                webSocketClient.sendEnvelope(BuddyMessageTypes.AUDIO_START, startPayload)
                            }
                            if (event.frame.sequence == 0L) {
                                runCatching {
                                    Log.i(
                                        "RobotAudioBridge",
                                        "Sending first outbound frame bytes=${event.frame.audioBytes.size}"
                                    )
                                }
                            }
                            webSocketClient.enqueueAudioFrame(event.frame)
                            if (event.frame.isLastFrame) {
                                activeOutboundStreamId?.let { streamId ->
                                    runCatching {
                                        Log.i(
                                            "RobotAudioBridge",
                                            "AUDIO_END phone_to_robot stream=$streamId seq=${event.frame.sequence}"
                                        )
                                    }
                                    BuddyTraceBus.record(
                                        category = TraceCategory.AUDIO_SPK,
                                        title = "ESP32 Speaker TX end",
                                        detail = "stream=$streamId frames=${event.frame.sequence}",
                                        robotId = event.robotId
                                    )
                                    val endPayload = ProtocolSerializer.encodePayload(
                                        AudioEndPayload(streamId = streamId, reason = "completed")
                                    )
                                    webSocketClient.sendEnvelope(BuddyMessageTypes.AUDIO_END, endPayload)
                                }
                                activeOutboundStreamId = null
                            }
                        } else {
                            if (event.frame.sequence == 0L) {
                                runCatching {
                                    Log.w(
                                        "RobotAudioBridge",
                                        "Dropped robot speaker audio: WS=${webSocketClient.connectionState.value}"
                                    )
                                }
                            }
                            activeOutboundStreamId = null
                        }
                    }

                    is AudioPipelineEvent.BargeInTriggered -> {
                        runCatching { Log.i("RobotAudioBridge", "Barge-in triggered: ${event.reason}") }
                        webSocketClient.clearOutboundAudioQueue()
                        activeOutboundStreamId?.let { streamId ->
                            if (webSocketClient.connectionState.value == WebSocketConnectionState.CONNECTED) {
                                val endPayload = ProtocolSerializer.encodePayload(
                                    AudioEndPayload(streamId = streamId, reason = event.reason)
                                )
                                webSocketClient.sendEnvelope(BuddyMessageTypes.AUDIO_END, endPayload)
                            }
                        }
                        activeOutboundStreamId = null
                    }

                    is AudioPipelineEvent.TranscriptReady -> {
                        if (event.isFinal && event.text.isNotBlank()) {
                            val prefs = BuddyRuntimeConfig.prefs.value
                            when (val decision = WakeWordCoordinator.evaluateTranscript(
                                rawTranscript = event.text,
                                language = prefs.language,
                                wakeWordEnabled = prefs.enableWakeWord
                            )) {
                                is WakeWordDecision.IgnoreAmbient -> {
                                    BuddyTraceBus.record(
                                        category = TraceCategory.AI_WEB,
                                        title = "Ignored Ambient (awaiting \"Buddy\")",
                                        detail = "\"${event.text}\"",
                                        level = TraceLevel.DEBUG,
                                        robotId = event.robotId
                                    )
                                }

                                is WakeWordDecision.WakeOnly -> {
                                    BuddyTraceBus.record(
                                        category = TraceCategory.AI_WEB,
                                        title = "Wake Word \"Buddy\" -> Conversation Active",
                                        detail = "Heard=\"${event.text}\" | Reply=\"${decision.ackPrompt}\"",
                                        level = TraceLevel.INFO,
                                        robotId = event.robotId
                                    )
                                    scope.launch {
                                        audioPipeline.speakResponse(event.robotId, decision.ackPrompt)
                                        WakeWordCoordinator.refreshConversationWindowIfActive()
                                    }
                                }

                                is WakeWordDecision.EndConversation -> {
                                    BuddyTraceBus.record(
                                        category = TraceCategory.AI_WEB,
                                        title = "Conversation Ended -> Standby (\"Buddy\")",
                                        detail = "\"${event.text}\"",
                                        level = TraceLevel.INFO,
                                        robotId = event.robotId
                                    )
                                    scope.launch {
                                        audioPipeline.speakResponse(event.robotId, decision.goodbyePrompt)
                                    }
                                }

                                is WakeWordDecision.RouteToAi -> {
                                    val traceTitle = when {
                                        !prefs.enableWakeWord -> "Routing ESP32 Voice -> AI"
                                        decision.triggeredByWakeWord -> "Wake Word \"Buddy\" + Query -> AI"
                                        else -> "Conversation Follow-Up -> AI"
                                    }
                                    BuddyTraceBus.record(
                                        category = TraceCategory.AI_WEB,
                                        title = traceTitle,
                                        detail = "\"${decision.query}\"",
                                        level = TraceLevel.INFO,
                                        robotId = event.robotId
                                    )
                                    scope.launch {
                                        val res = conversationRouter.route(
                                            ConversationInput(robotId = event.robotId, text = decision.query)
                                        )
                                        when (res) {
                                            is ConversationRouteResult.AiReply -> {
                                                audioPipeline.speakResponse(event.robotId, res.text)
                                            }
                                            is ConversationRouteResult.SafetyCommandExecuted -> {
                                                BuddyTraceBus.record(
                                                    category = TraceCategory.SYSTEM,
                                                    title = "Car SAFETY STOP Dispatched",
                                                    detail = "action=${res.action.wireName} dispatched=${res.dispatched}",
                                                    robotId = event.robotId
                                                )
                                            }
                                            is ConversationRouteResult.AllowlistedCommandExecuted -> {
                                                BuddyTraceBus.record(
                                                    category = TraceCategory.SYSTEM,
                                                    title = "Car Movement Command Dispatched",
                                                    detail = "action=${res.action.wireName} dispatched=${res.dispatched}",
                                                    robotId = event.robotId
                                                )
                                            }
                                            else -> Unit
                                        }
                                        WakeWordCoordinator.refreshConversationWindowIfActive()
                                    }
                                }
                            }
                        }
                    }

                    else -> Unit
                }
            }
        }

        // 2. Inbound ESP32-S3 mic frames -> AudioPipeline
        scope.launch {
            webSocketClient.inboundAudio.collect { frame ->
                inboundFrameCounter.incrementAndGet()
                val robotId = robotManager.activeRobotId.value
                    ?: robotManager.robots.value.keys.firstOrNull()
                    ?: return@collect
                if (audioPipeline.activeRouting.value?.robotId != robotId) {
                    configureRoutingForRobot(robotId)
                }
                audioPipeline.ingestRobotAudioFrame(robotId, frame)
            }
        }

        // 3. Inbound protocol status envelopes -> RobotManager
        scope.launch {
            webSocketClient.inboundMessages.collect { env ->
                when (env.type) {
                    BuddyMessageTypes.ROBOT_STATUS -> {
                        val status = runCatching {
                            ProtocolSerializer.decodePayload<RobotStatusPayload>(env.payload)
                        }.getOrNull() ?: return@collect
                        val targetId = robotManager.getSessionState(env.robotId)?.robotId
                            ?: robotManager.activeRobotId.value
                            ?: return@collect
                        robotManager.updateConnectionAndTelemetry(
                            robotId = targetId,
                            connectionMode = RobotConnectionMode.WIFI_WEBSOCKET,
                            batteryPercent = status.batteryPercent,
                            wifiRssi = status.wifiRssi,
                            safetyStopActive = status.safetyStopActive
                        )
                    }
                }
            }
        }

        // 4. Automatically activate robot audio routing and keep-alive ForegroundService when WebSocket connects
        scope.launch {
            webSocketClient.connectionState.collect { connState ->
                if (connState == WebSocketConnectionState.CONNECTED) {
                    val activeId = robotManager.activeRobotId.value
                    if (activeId != null && activeId != "buddy-phone-local") {
                        configureRoutingForRobot(activeId)
                    }
                    val targetId = activeId ?: "buddy-esp32s3-01"
                    val robotName = robotManager.getSessionState(targetId)?.displayName ?: "Buddy ESP32-S3"
                    val hasMic = ContextCompat.checkSelfPermission(
                        context,
                        Manifest.permission.RECORD_AUDIO
                    ) == PackageManager.PERMISSION_GRANTED
                    runCatching {
                        ContextCompat.startForegroundService(
                            context,
                            BuddyRobotSessionService.createStartIntent(
                                context = context,
                                robotId = targetId,
                                robotName = robotName,
                                includeMicrophone = hasMic
                            )
                        )
                    }.onFailure { err ->
                        runCatching { Log.w("RobotAudioBridge", "FGS start skipped: ${err.message}") }
                    }
                } else if (connState == WebSocketConnectionState.CLOSED ||
                    connState == WebSocketConnectionState.DISCONNECTED
                ) {
                    activeOutboundStreamId = null
                    activeInboundMicStreamId = null
                    WakeWordCoordinator.disarmToWakeWord()
                    runCatching {
                        context.startService(BuddyRobotSessionService.createStopIntent(context))
                    }
                }
            }
        }

        // 5. Auto-start/stop continuous hands-free ESP32 mic streaming when ROBOT_MIC_WIFI is active over WS
        scope.launch {
            combine(
                webSocketClient.connectionState,
                audioPipeline.activeRouting
            ) { connState, routing -> connState to routing }
                .collect { (connState, routing) ->
                    val shouldStream = connState == WebSocketConnectionState.CONNECTED &&
                        routing?.source == AudioSource.ROBOT_MIC_WIFI &&
                        routing.robotId != "buddy-phone-local"
                    if (shouldStream && activeInboundMicStreamId == null) {
                        val streamId = "mic-auto-${routing!!.robotId}-${System.currentTimeMillis()}"
                        val startPayload = ProtocolSerializer.encodePayload(
                            AudioStartPayload(streamId = streamId, direction = "robot_to_phone")
                        )
                        if (webSocketClient.sendEnvelope(BuddyMessageTypes.AUDIO_START, startPayload) != null) {
                            activeInboundMicStreamId = streamId
                            inboundFrameCounter.set(0L)
                            BuddyTraceBus.record(
                                category = TraceCategory.AUDIO_MIC,
                                title = "Auto-started ESP32 Mic stream",
                                detail = "stream=$streamId (${routing.format.languageTag})",
                                robotId = routing.robotId
                            )
                        }
                    } else if (!shouldStream && activeInboundMicStreamId != null) {
                        val oldId = activeInboundMicStreamId
                        activeInboundMicStreamId = null
                        if (connState == WebSocketConnectionState.CONNECTED && oldId != null) {
                            val endPayload = ProtocolSerializer.encodePayload(
                                AudioEndPayload(streamId = oldId, reason = "routing_changed")
                            )
                            webSocketClient.sendEnvelope(BuddyMessageTypes.AUDIO_END, endPayload)
                        }
                    }
                }
        }
    }

    private fun configureRoutingForRobot(robotId: String) {
        val session = robotManager.getSessionState(robotId)
        val settings = settingsRepository.settings.value
        val source = session?.preferredAudioSource
            ?.let { runCatching { AudioSource.valueOf(it) }.getOrNull() }
            ?: settings.defaultAudioSource
        val sink = session?.preferredAudioSink
            ?.let { runCatching { AudioSink.valueOf(it) }.getOrNull() }
            ?: settings.defaultAudioSink
        val langTag = BuddyRuntimeConfig.prefs.value.language.tag
        audioPipeline.configureRouting(
            AudioRoutingConfig(
                robotId = robotId,
                source = source,
                sink = sink,
                allowCloudAudioStreaming = settings.streamRawAudioToCloud,
                format = AudioFormatConfig(languageTag = langTag)
            )
        )
    }
}
