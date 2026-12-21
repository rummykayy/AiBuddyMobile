package com.buddy.mobile.ai

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.util.Log
import androidx.core.content.ContextCompat
import com.buddy.mobile.ai.audio.AndroidMediaCodecOpusCodec
import com.buddy.mobile.ai.audio.AudioFormatConfig
import com.buddy.mobile.ai.audio.AudioPipeline
import com.buddy.mobile.ai.audio.AudioPipelineEvent
import com.buddy.mobile.ai.audio.AudioRoutingConfig
import com.buddy.mobile.ai.audio.AudioSink
import com.buddy.mobile.ai.audio.AudioSource
import com.buddy.mobile.ai.conversation.ConversationInput
import com.buddy.mobile.ai.conversation.ConversationRouteResult
import com.buddy.mobile.ai.conversation.ConversationRouter
import com.buddy.mobile.ai.conversation.ConversationStreamEvent
import com.buddy.mobile.ai.conversation.RobotConnectionMode
import com.buddy.mobile.ai.conversation.RobotManager
import com.buddy.mobile.connectivity.protocol.AudioEndPayload
import com.buddy.mobile.connectivity.protocol.AudioStartPayload
import com.buddy.mobile.connectivity.protocol.BuddyMessageTypes
import com.buddy.mobile.connectivity.protocol.ProtocolSerializer
import com.buddy.mobile.connectivity.protocol.RobotStatusPayload
import com.buddy.mobile.connectivity.protocol.HeartbeatPayload
import com.buddy.mobile.connectivity.websocket.BuddyWebSocketClient
import com.buddy.mobile.connectivity.websocket.WebSocketConnectionState
import com.buddy.mobile.core.common.BuddyRuntimeConfig
import com.buddy.mobile.core.common.BuddyTraceBus
import com.buddy.mobile.core.common.TraceCategory
import com.buddy.mobile.core.common.TraceLevel
import com.buddy.mobile.core.common.WakeWordCoordinator
import com.buddy.mobile.core.common.MemoryFactParser
import com.buddy.mobile.core.common.WakeWordDecision
import com.buddy.mobile.core.database.MemoryCategory
import com.buddy.mobile.core.database.MemoryRepository
import com.buddy.mobile.feature.settings.SettingsRepository
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.delay
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import com.buddy.mobile.core.common.BuddyConversationPhase
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.launch
import java.util.concurrent.ConcurrentHashMap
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
    private val settingsRepository: SettingsRepository,
    private val memoryRepository: MemoryRepository
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val started = AtomicBoolean(false)
    private val inboundFrameCounter = AtomicLong(0L)
    private val phoneOpusAvailable by lazy { AndroidMediaCodecOpusCodec().isAvailable }
    private val negotiatedRobotCodecs = ConcurrentHashMap<String, String>()
    private val activeRouteJobs = ConcurrentHashMap<String, Job>()

    @Volatile
    private var activeOutboundStreamId: String? = null

    @Volatile
    private var activeInboundMicStreamId: String? = null

    fun start() {
        if (!started.compareAndSet(false, true)) return

        // Sync selected robot mode & per-mode overrides to ESP32-S3 and local mic mute.
        scope.launch {
            combine(
                webSocketClient.connectionState,
                BuddyRuntimeConfig.prefs
            ) { connection, prefs ->
                Triple(connection, prefs.robotMode, prefs.configFor(prefs.robotMode))
            }.collectLatest { (connection, mode, cfg) ->
                audioPipeline.setMicMuted(!cfg.micEnabled)
                if (connection != WebSocketConnectionState.CONNECTED) return@collectLatest
                webSocketClient.sendEnvelope(
                    "robot.mode.set",
                    buildJsonObject {
                        put("mode", mode.wireName)
                        put("light", cfg.oledLightEnabled)
                        put("mic", cfg.micEnabled)
                        put("speaker", cfg.speakerEnabled)
                        put("motors", cfg.motorsEnabled)
                        put("camera", cfg.cameraEnabled)
                    }
                )
            }
        }

        // The OLED follows the conversation window, not the continuous wake-word stream.
        scope.launch {
            combine(
                webSocketClient.connectionState,
                BuddyRuntimeConfig.conversationWindow,
                BuddyRuntimeConfig.prefs,
                audioPipeline.isMicMuted
            ) { connection, window, prefs, muted ->
                listOf(connection, window, prefs.enableWakeWord, muted)
            }.collectLatest { tuple ->
                val connection = tuple[0] as WebSocketConnectionState
                val window = tuple[1] as com.buddy.mobile.core.common.BuddyConversationWindowState
                val wakeEnabled = tuple[2] as Boolean
                val muted = tuple[3] as Boolean
                if (connection != WebSocketConnectionState.CONNECTED) return@collectLatest
                do {
                    val remaining = when {
                        muted -> 0L
                        !wakeEnabled -> WakeWordCoordinator.DEFAULT_CONVERSATION_WINDOW_MS
                        window.phase != BuddyConversationPhase.ACTIVE_CONVERSATION -> 0L
                        else -> (window.expiresAtMs - System.currentTimeMillis()).coerceIn(
                            0L, WakeWordCoordinator.DEFAULT_CONVERSATION_WINDOW_MS)
                    }
                    webSocketClient.sendEnvelope("voice.window", buildJsonObject { put("remaining_ms", remaining) })
                    if (wakeEnabled || muted) break
                    delay(3000)
                } while (true)
            }
        }

        // Expire without waiting for a subsequent transcript. A new turn cancels the old timer.
        scope.launch {
            BuddyRuntimeConfig.conversationWindow.collectLatest { window ->
                if (window.phase != BuddyConversationPhase.ACTIVE_CONVERSATION) return@collectLatest
                delay((window.expiresAtMs - System.currentTimeMillis()).coerceAtLeast(0L))
                if (activeRouteJobs.values.any { it.isActive } ||
                    audioPipeline.state.value == com.buddy.mobile.ai.audio.AudioPipelineState.SPEAKING) {
                    WakeWordCoordinator.refreshConversationWindowIfActive()
                } else {
                    WakeWordCoordinator.expireIfIdle()
                }
            }
        }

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
                                val activeCodec = audioPipeline.activeRouting.value?.format?.codec ?: "pcm_s16le"
                                val startPayload = ProtocolSerializer.encodePayload(
                                    AudioStartPayload(
                                        streamId = streamId,
                                        codec = activeCodec,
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
                        activeRouteJobs.remove(event.robotId)?.cancel()
                        conversationRouter.cancelActiveGeneration(event.robotId)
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
                        if (event.isFinal && event.text.isNotBlank() &&
                            !audioPipeline.isMicMuted.value &&
                            webSocketClient.connectionState.value == WebSocketConnectionState.CONNECTED &&
                            audioPipeline.activeRouting.value?.robotId == event.robotId) {
                            val prefs = BuddyRuntimeConfig.prefs.value
                            when (val decision = WakeWordCoordinator.evaluateTranscript(
                                rawTranscript = event.text,
                                language = prefs.language,
                                wakeWordEnabled = prefs.enableWakeWord,
                                speechStartedAtMs = event.speechStartedAtMs
                            )) {
                                is WakeWordDecision.IgnoreAmbient -> {
                                    BuddyTraceBus.record(
                                        category = TraceCategory.STT,
                                        title = "Wake word not matched (ignored)",
                                        detail = "Heard=\"${event.text}\"",
                                        level = TraceLevel.DEBUG,
                                        robotId = event.robotId
                                    )
                                }

                                is WakeWordDecision.WakeOnly -> {
                                    BuddyTraceBus.record(
                                        category = TraceCategory.AI_WEB,
                                        title = "Wake Word \"Mavi\" -> Live Conversation Active",
                                        detail = "Heard=\"${event.text}\" | Reply=\"${decision.ackPrompt}\"",
                                        level = TraceLevel.INFO,
                                        robotId = event.robotId
                                    )
                                    scope.launch {
                                        audioPipeline.speakResponse(event.robotId, decision.ackPrompt)?.join()
                                        WakeWordCoordinator.refreshConversationWindowIfActive()
                                    }
                                }

                                is WakeWordDecision.EndConversation -> {
                                    BuddyTraceBus.record(
                                        category = TraceCategory.AI_WEB,
                                        title = "Conversation Ended -> Standby (\"Mavi\")",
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
                                        decision.triggeredByWakeWord -> "Wake Word \"Mavi\" + Query -> AI"
                                        else -> "Conversation Follow-Up -> AI"
                                    }
                                    BuddyTraceBus.record(
                                        category = TraceCategory.AI_WEB,
                                        title = traceTitle,
                                        detail = "\"${decision.query}\"",
                                        level = TraceLevel.INFO,
                                        robotId = event.robotId
                                    )
                                    MemoryFactParser.extract(decision.query)?.let { fact ->
                                        scope.launch {
                                            val resolvedAccount = robotManager.getSessionState(event.robotId)?.accountId ?: "local"
                                            memoryRepository.saveMemory(
                                                accountId = resolvedAccount,
                                                robotId = event.robotId,
                                                category = MemoryCategory.LONG_TERM,
                                                content = fact,
                                                sourceSummary = "voice"
                                            )
                                            BuddyTraceBus.record(
                                                category = TraceCategory.SYSTEM,
                                                title = "Memory Saved (Local)",
                                                detail = fact,
                                                level = TraceLevel.INFO,
                                                robotId = event.robotId
                                            )
                                        }
                                    }
                                    activeRouteJobs.remove(event.robotId)?.cancel()
                                    val routeJob = scope.launch {
                                        val sentenceChannel = Channel<String>(capacity = 32)
                                        var ttsStarted = false
                                        var playback: Job? = null
                                        try {
                                            conversationRouter.routeStreaming(
                                                ConversationInput(robotId = event.robotId, text = decision.query)
                                            ).collect { streamEv ->
                                                when (streamEv) {
                                                    is ConversationStreamEvent.SentenceChunk -> {
                                                        if (!ttsStarted) {
                                                            ttsStarted = true
                                                            playback = audioPipeline.speakStreaming(
                                                                event.robotId,
                                                                sentenceChannel.receiveAsFlow()
                                                            )
                                                        }
                                                        sentenceChannel.send(streamEv.sentence)
                                                    }
                                                    is ConversationStreamEvent.Completed -> {
                                                        sentenceChannel.close()
                                                        when (val res = streamEv.result) {
                                                            is ConversationRouteResult.AiReply -> {
                                                                if (!ttsStarted && res.text.isNotBlank()) {
                                                                    playback = audioPipeline.speakResponse(event.robotId, res.text)
                                                                }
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
                                                    }
                                                }
                                            }
                                        } finally {
                                            sentenceChannel.close()
                                            playback?.join()
                                            activeRouteJobs.remove(event.robotId, coroutineContext[Job]!!)
                                        }
                                        WakeWordCoordinator.refreshConversationWindowIfActive()
                                    }
                                    activeRouteJobs[event.robotId] = routeJob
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
                if (audioPipeline.isMicMuted.value) return@collect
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
                    BuddyMessageTypes.CONNECTION_HEARTBEAT -> {
                        val hb = runCatching {
                            ProtocolSerializer.decodePayload<HeartbeatPayload>(env.payload)
                        }.getOrNull() ?: return@collect
                        robotManager.updateConnectionAndTelemetry(
                            robotId = env.robotId, wifiRssi = hb.wifiRssi,
                            safetyStopActive = hb.safetyStop, motorPwmReady = hb.motorPwmReady
                        )
                    }
                    BuddyMessageTypes.ROBOT_STATUS -> {
                        val status = runCatching {
                            ProtocolSerializer.decodePayload<RobotStatusPayload>(env.payload)
                        }.getOrNull() ?: return@collect
                        val targetId = robotManager.getSessionState(env.robotId)?.robotId
                            ?: robotManager.activeRobotId.value
                            ?: return@collect
                        val desiredCodec = if (phoneOpusAvailable &&
                            status.supportedAudioCodecs.any { it.equals("opus", ignoreCase = true) }
                        ) {
                            "opus"
                        } else {
                            "pcm_s16le"
                        }
                        if (negotiatedRobotCodecs.put(targetId, desiredCodec) != desiredCodec) {
                            configureRoutingForRobot(targetId)
                        }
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
                    val robotName = robotManager.getSessionState(targetId)?.displayName ?: "MAVI ESP32-S3"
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
                                includeMicrophone = hasMic && !audioPipeline.isMicMuted.value
                            )
                        )
                    }.onFailure { err ->
                        runCatching { Log.w("RobotAudioBridge", "FGS start skipped: ${err.message}") }
                    }
                } else {
                    WakeWordCoordinator.disarmToWakeWord()
                    activeRouteJobs.values.forEach { it.cancel() }
                    activeRouteJobs.clear()
                    robotManager.robots.value.values.filter { it.connectionMode == RobotConnectionMode.WIFI_WEBSOCKET }
                        .forEach { robotManager.updateConnectionAndTelemetry(it.robotId, connectionMode = RobotConnectionMode.DISCONNECTED) }
                    if (audioPipeline.activeRouting.value?.source == AudioSource.ROBOT_MIC_WIFI) audioPipeline.stopStream()
                }
                if (connState == WebSocketConnectionState.CLOSED ||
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

        // 5. Auto-start/stop continuous hands-free ESP32 mic streaming when ROBOT_MIC_WIFI is active & unmuted
        scope.launch {
            combine(
                webSocketClient.connectionState,
                audioPipeline.activeRouting,
                audioPipeline.isMicMuted
            ) { connState, routing, muted -> Triple(connState, routing, muted) }
                .collect { (connState, routing, muted) ->
                    val shouldStream = connState == WebSocketConnectionState.CONNECTED &&
                        routing?.source == AudioSource.ROBOT_MIC_WIFI &&
                        routing.robotId != "buddy-phone-local" &&
                        !muted
                    if (shouldStream && routing != null && activeInboundMicStreamId == null) {
                        val streamId = "mic-auto-${routing.robotId}-${System.currentTimeMillis()}"
                        val startPayload = ProtocolSerializer.encodePayload(
                            AudioStartPayload(
                                streamId = streamId,
                                codec = routing.format.codec,
                                direction = "robot_to_phone"
                            )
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
                                AudioEndPayload(
                                    streamId = oldId,
                                    reason = if (muted) "mic_muted" else "routing_changed"
                                )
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
        val codec = negotiatedRobotCodecs[robotId] ?: "pcm_s16le"
        audioPipeline.configureRouting(
            AudioRoutingConfig(
                robotId = robotId,
                source = source,
                sink = sink,
                allowCloudAudioStreaming = settings.streamRawAudioToCloud,
                format = AudioFormatConfig(languageTag = langTag, codec = codec)
            )
        )
    }
}
