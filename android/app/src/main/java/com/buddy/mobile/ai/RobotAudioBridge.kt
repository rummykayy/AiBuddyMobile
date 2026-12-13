package com.buddy.mobile.ai

import android.util.Log
import com.buddy.mobile.ai.audio.AudioFormatConfig
import com.buddy.mobile.ai.audio.AudioPipeline
import com.buddy.mobile.ai.audio.AudioPipelineEvent
import com.buddy.mobile.ai.audio.AudioRoutingConfig
import com.buddy.mobile.ai.audio.AudioSink
import com.buddy.mobile.ai.audio.AudioSource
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
import com.buddy.mobile.feature.settings.SettingsRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicBoolean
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
    private val audioPipeline: AudioPipeline,
    private val webSocketClient: BuddyWebSocketClient,
    private val robotManager: RobotManager,
    private val settingsRepository: SettingsRepository
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val started = AtomicBoolean(false)

    @Volatile
    private var activeOutboundStreamId: String? = null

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

                    else -> Unit
                }
            }
        }

        // 2. Inbound ESP32-S3 mic frames -> AudioPipeline
        scope.launch {
            webSocketClient.inboundAudio.collect { frame ->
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

        // 4. Automatically activate robot audio routing when WebSocket connects
        scope.launch {
            webSocketClient.connectionState.collect { connState ->
                if (connState == WebSocketConnectionState.CONNECTED) {
                    val activeId = robotManager.activeRobotId.value
                    if (activeId != null && activeId != "buddy-phone-local") {
                        configureRoutingForRobot(activeId)
                    }
                } else if (connState == WebSocketConnectionState.CLOSED ||
                    connState == WebSocketConnectionState.DISCONNECTED
                ) {
                    activeOutboundStreamId = null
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
