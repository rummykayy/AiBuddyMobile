package com.buddy.mobile.feature.conversation

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.buddy.mobile.ai.audio.AudioFormatConfig
import com.buddy.mobile.ai.audio.AudioPipeline
import com.buddy.mobile.ai.audio.AudioPipelineEvent
import com.buddy.mobile.ai.audio.AudioPipelineState
import com.buddy.mobile.ai.audio.AudioRoutingConfig
import com.buddy.mobile.ai.audio.AudioSink
import com.buddy.mobile.ai.audio.AudioSource
import com.buddy.mobile.ai.conversation.ConversationInput
import com.buddy.mobile.ai.conversation.ConversationRouteResult
import com.buddy.mobile.ai.conversation.ConversationRouter
import com.buddy.mobile.ai.conversation.ConversationTurn
import com.buddy.mobile.ai.conversation.RobotConnectionMode
import com.buddy.mobile.ai.conversation.RobotManager
import com.buddy.mobile.ai.conversation.RobotSessionState
import com.buddy.mobile.connectivity.protocol.AudioEndPayload
import com.buddy.mobile.connectivity.protocol.AudioStartPayload
import com.buddy.mobile.connectivity.protocol.BuddyMessageTypes
import com.buddy.mobile.connectivity.protocol.ProtocolSerializer
import com.buddy.mobile.connectivity.websocket.BuddyWebSocketClient
import com.buddy.mobile.connectivity.websocket.WebSocketConnectionState
import com.buddy.mobile.core.common.BuddyConversationPhase
import com.buddy.mobile.core.common.BuddyLanguage
import com.buddy.mobile.core.common.BuddyRuntimeConfig
import com.buddy.mobile.core.common.BuddyTraceBus
import com.buddy.mobile.core.common.TraceCategory
import com.buddy.mobile.core.common.WakeWordCoordinator
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import javax.inject.Inject

data class ConversationUiState(
    val robots: List<RobotSessionState> = emptyList(),
    val activeRobot: RobotSessionState? = null,
    val turns: List<ConversationTurn> = emptyList(),
    val audioSource: AudioSource = AudioSource.PHONE_MIC,
    val audioSink: AudioSink = AudioSink.PHONE_SPEAKER,
    val audioState: AudioPipelineState = AudioPipelineState.IDLE,
    val preferCloud: Boolean = false,
    val draftMessage: String = "",
    val isRouting: Boolean = false,
    val isMicListening: Boolean = false,
    val isWebSocketConnected: Boolean = false,
    val language: BuddyLanguage = BuddyLanguage.ENGLISH,
    val webGroundingEnabled: Boolean = true,
    val wakeWordEnabled: Boolean = true,
    val isWakeWordConversationActive: Boolean = false,
    val partialTranscript: String? = null,
    val lastEventBanner: String? = null
)

@HiltViewModel
class ConversationViewModel @Inject constructor(
    private val robotManager: RobotManager,
    private val conversationRouter: ConversationRouter,
    private val audioPipeline: AudioPipeline,
    private val webSocketClient: BuddyWebSocketClient
) : ViewModel() {

    private data class LocalUiControls(
        val audioSource: AudioSource = AudioSource.PHONE_MIC,
        val audioSink: AudioSink = AudioSink.PHONE_SPEAKER,
        val preferCloud: Boolean = false,
        val draftMessage: String = "",
        val isRouting: Boolean = false,
        val isMicListening: Boolean = false,
        val partialTranscript: String? = null,
        val lastEventBanner: String? = null
    )

    private val controls = MutableStateFlow(LocalUiControls())

    @Volatile
    private var activeRobotMicStreamId: String? = null

    private val baseFlow = combine(
        robotManager.robots,
        robotManager.activeRobotId,
        audioPipeline.state,
        webSocketClient.connectionState,
        controls
    ) { robotsMap, activeId, audioState, wsState, ctrl ->
        val activeSession = activeId?.let { robotsMap[it] } ?: robotsMap.values.firstOrNull()
        ConversationUiState(
            robots = robotsMap.values.toList(),
            activeRobot = activeSession,
            turns = activeSession?.contextTurns.orEmpty(),
            audioSource = ctrl.audioSource,
            audioSink = ctrl.audioSink,
            audioState = audioState,
            preferCloud = ctrl.preferCloud,
            draftMessage = ctrl.draftMessage,
            isRouting = ctrl.isRouting,
            isMicListening = ctrl.isMicListening,
            isWebSocketConnected = wsState == WebSocketConnectionState.CONNECTED,
            partialTranscript = ctrl.partialTranscript,
            lastEventBanner = ctrl.lastEventBanner
        )
    }

    val uiState: StateFlow<ConversationUiState> = combine(
        baseFlow,
        BuddyRuntimeConfig.prefs,
        BuddyRuntimeConfig.conversationWindow
    ) { base, prefs, win ->
        base.copy(
            language = prefs.language,
            webGroundingEnabled = prefs.enableWebSearchGrounding,
            wakeWordEnabled = prefs.enableWakeWord,
            isWakeWordConversationActive = prefs.enableWakeWord &&
                win.phase == BuddyConversationPhase.ACTIVE_CONVERSATION &&
                System.currentTimeMillis() < win.expiresAtMs
        )
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5_000),
        initialValue = ConversationUiState()
    )

    init {
        viewModelScope.launch {
            audioPipeline.events.collect { event ->
                when (event) {
                    is AudioPipelineEvent.BargeInTriggered -> {
                        conversationRouter.cancelActiveGeneration(event.robotId)
                        controls.update {
                            it.copy(lastEventBanner = "Barge-in interrupted (${event.reason})")
                        }
                    }

                    is AudioPipelineEvent.TranscriptReady -> {
                        if (event.isFinal) {
                            controls.update {
                                it.copy(
                                    isMicListening = false,
                                    partialTranscript = null,
                                    lastEventBanner = "Heard via Robot Mic: \"${event.text}\""
                                )
                            }
                        }
                    }

                    is AudioPipelineEvent.StreamError -> {
                        activeRobotMicStreamId = null
                        controls.update {
                            it.copy(
                                isMicListening = false,
                                partialTranscript = null,
                                lastEventBanner = "Audio error: ${event.message}"
                            )
                        }
                    }

                    else -> Unit
                }
            }
        }

        // Sync audio source/sink and AudioPipeline routing whenever activeRobot or its preferences change.
        viewModelScope.launch {
            combine(robotManager.robots, robotManager.activeRobotId) { robotsMap, activeId ->
                activeId?.let { robotsMap[it] } ?: robotsMap.values.firstOrNull()
            }
                .map { session ->
                    session?.let {
                        Triple(
                            it.robotId,
                            runCatching { AudioSource.valueOf(it.preferredAudioSource) }
                                .getOrDefault(AudioSource.ROBOT_MIC_WIFI),
                            runCatching { AudioSink.valueOf(it.preferredAudioSink) }
                                .getOrDefault(AudioSink.ROBOT_SPEAKER_WIFI)
                        )
                    }
                }
                .distinctUntilChanged()
                .collect { triple ->
                    if (triple != null) {
                        val (robotId, src, sink) = triple
                        controls.update { it.copy(audioSource = src, audioSink = sink) }
                        applyAudioRouting(robotId, src, sink)
                    }
                }
        }

        // Reset robot-mic listening state cleanly if WebSocket drops while streaming.
        viewModelScope.launch {
            webSocketClient.connectionState.collect { wsState ->
                if (wsState != WebSocketConnectionState.CONNECTED && activeRobotMicStreamId != null) {
                    activeRobotMicStreamId = null
                    controls.update {
                        it.copy(
                            isMicListening = false,
                            partialTranscript = null,
                            lastEventBanner = "Robot WebSocket disconnected"
                        )
                    }
                }
            }
        }
    }

    fun selectRobot(robotId: String) {
        robotManager.selectActiveRobot(robotId).onSuccess { session ->
            val src = runCatching { AudioSource.valueOf(session.preferredAudioSource) }
                .getOrDefault(AudioSource.ROBOT_MIC_WIFI)
            val sink = runCatching { AudioSink.valueOf(session.preferredAudioSink) }
                .getOrDefault(AudioSink.ROBOT_SPEAKER_WIFI)
            controls.update { it.copy(audioSource = src, audioSink = sink) }
            applyAudioRouting(robotId, src, sink)
        }
    }

    fun setAudioSource(source: AudioSource) {
        controls.update { it.copy(audioSource = source) }
        val activeId = uiState.value.activeRobot?.robotId ?: return
        val sink = controls.value.audioSink
        robotManager.updateAudioPreferences(activeId, source.name, sink.name)
        applyAudioRouting(activeId, source, sink)
    }

    fun setAudioSink(sink: AudioSink) {
        controls.update { it.copy(audioSink = sink) }
        val activeId = uiState.value.activeRobot?.robotId ?: return
        val source = controls.value.audioSource
        robotManager.updateAudioPreferences(activeId, source.name, sink.name)
        applyAudioRouting(activeId, source, sink)
    }

    fun setLanguage(language: BuddyLanguage) {
        BuddyRuntimeConfig.update { it.copy(language = language) }
        val activeId = uiState.value.activeRobot?.robotId
        if (activeId != null) {
            applyAudioRouting(activeId, controls.value.audioSource, controls.value.audioSink)
        }
        controls.update {
            it.copy(lastEventBanner = "Voice & AI language: ${language.displayName} (${language.nativeName})")
        }
        BuddyTraceBus.record(
            category = TraceCategory.SYSTEM,
            title = "Language switched in Talk",
            detail = "${language.displayName} (${language.tag})",
            robotId = activeId
        )
    }

    fun toggleLanguage() {
        val next = if (BuddyRuntimeConfig.prefs.value.language == BuddyLanguage.ENGLISH) {
            BuddyLanguage.TAMIL
        } else {
            BuddyLanguage.ENGLISH
        }
        setLanguage(next)
    }

    fun toggleWakeWordConversationState() {
        val prefs = BuddyRuntimeConfig.prefs.value
        if (!prefs.enableWakeWord) {
            BuddyRuntimeConfig.update { it.copy(enableWakeWord = true) }
            WakeWordCoordinator.disarmToWakeWord()
            controls.update { it.copy(lastEventBanner = "Wake word \"Buddy\" enabled — say \"Buddy\" to talk") }
            return
        }
        if (WakeWordCoordinator.isConversationActive()) {
            WakeWordCoordinator.disarmToWakeWord()
            controls.update { it.copy(lastEventBanner = "Standing by — say \"Buddy\" to start conversation") }
        } else {
            WakeWordCoordinator.activateConversationWindow()
            controls.update { it.copy(lastEventBanner = "Conversation active (45s) — speak directly without \"Buddy\"") }
        }
    }

    private fun applyAudioRouting(robotId: String, source: AudioSource, sink: AudioSink) {
        val langTag = BuddyRuntimeConfig.prefs.value.language.tag
        audioPipeline.configureRouting(
            AudioRoutingConfig(
                robotId = robotId,
                source = source,
                sink = sink,
                allowCloudAudioStreaming = false,
                format = AudioFormatConfig(languageTag = langTag)
            )
        )
    }

    fun updateDraft(text: String) {
        controls.update { it.copy(draftMessage = text) }
    }

    fun togglePreferCloud(enabled: Boolean) {
        controls.update { it.copy(preferCloud = enabled) }
    }

    private fun ensureActiveOrPhoneSession(): String {
        uiState.value.activeRobot?.robotId?.let { return it }
        val localId = "buddy-phone-local"
        val existing = robotManager.robots.value[localId]
        if (existing == null) {
            robotManager.pairRobot(localId, "Phone Local AI")
            robotManager.updateConnectionAndTelemetry(
                robotId = localId,
                connectionMode = RobotConnectionMode.DISCONNECTED
            )
            robotManager.updateAudioPreferences(
                localId,
                AudioSource.PHONE_MIC.name,
                AudioSink.PHONE_SPEAKER.name
            )
        }
        robotManager.selectActiveRobot(localId)
        controls.update { it.copy(audioSource = AudioSource.PHONE_MIC, audioSink = AudioSink.PHONE_SPEAKER) }
        applyAudioRouting(localId, AudioSource.PHONE_MIC, AudioSink.PHONE_SPEAKER)
        return localId
    }

    fun toggleRobotMicListening() {
        val wsConnected = webSocketClient.connectionState.value == WebSocketConnectionState.CONNECTED
        val currentSource = controls.value.audioSource
        if (currentSource == AudioSource.ROBOT_MIC_WIFI && !wsConnected) {
            setAudioSource(AudioSource.PHONE_MIC)
            controls.update {
                it.copy(
                    isMicListening = false,
                    partialTranscript = null,
                    lastEventBanner = "Robot offline — switched mic to Phone Mic"
                )
            }
            return
        }
        if (currentSource != AudioSource.ROBOT_MIC_WIFI) return

        val robotId = uiState.value.activeRobot?.robotId ?: return
        if (!controls.value.isMicListening) {
            audioPipeline.bargeIn(robotId, reason = "robot_mic_ptt")
            if (audioPipeline.activeRouting.value?.robotId != robotId ||
                audioPipeline.activeRouting.value?.source != AudioSource.ROBOT_MIC_WIFI
            ) {
                applyAudioRouting(robotId, AudioSource.ROBOT_MIC_WIFI, controls.value.audioSink)
            }
            val streamId = "mic-$robotId-${System.currentTimeMillis()}"
            activeRobotMicStreamId = streamId
            val startPayload = ProtocolSerializer.encodePayload(
                AudioStartPayload(
                    streamId = streamId,
                    direction = "robot_to_phone"
                )
            )
            val sent = webSocketClient.sendEnvelope(BuddyMessageTypes.AUDIO_START, startPayload) != null
            if (sent) {
                controls.update {
                    it.copy(
                        isMicListening = true,
                        partialTranscript = null,
                        lastEventBanner = "Robot Mic (Wi-Fi) listening..."
                    )
                }
            } else {
                activeRobotMicStreamId = null
                controls.update {
                    it.copy(
                        isMicListening = false,
                        lastEventBanner = "Failed to send audio.start to robot"
                    )
                }
            }
        } else {
            val streamId = activeRobotMicStreamId ?: "mic-$robotId"
            activeRobotMicStreamId = null
            val endPayload = ProtocolSerializer.encodePayload(
                AudioEndPayload(
                    streamId = streamId,
                    reason = "user_stopped"
                )
            )
            webSocketClient.sendEnvelope(BuddyMessageTypes.AUDIO_END, endPayload)
            controls.update {
                it.copy(
                    isMicListening = false,
                    partialTranscript = null
                )
            }
        }
    }

    fun onMicListeningChanged(listening: Boolean) {
        if (listening) {
            val robotId = ensureActiveOrPhoneSession()
            val wsConnected = webSocketClient.connectionState.value == WebSocketConnectionState.CONNECTED
            if (controls.value.audioSource == AudioSource.ROBOT_MIC_WIFI && !wsConnected) {
                setAudioSource(AudioSource.PHONE_MIC)
                controls.update {
                    it.copy(lastEventBanner = "Robot offline — switched mic to Phone Mic")
                }
            }
            audioPipeline.bargeIn(robotId, reason = "phone_mic_ptt")
        }
        controls.update {
            it.copy(
                isMicListening = listening,
                partialTranscript = if (listening) it.partialTranscript else null
            )
        }
    }

    fun onPartialTranscript(text: String?) {
        controls.update { it.copy(partialTranscript = text) }
    }

    fun onMicError(message: String) {
        controls.update {
            it.copy(
                isMicListening = false,
                partialTranscript = null,
                lastEventBanner = message
            )
        }
    }

    fun onVoiceTranscript(spokenText: String) {
        val text = spokenText.trim()
        controls.update { it.copy(isMicListening = false, partialTranscript = null) }
        if (text.isEmpty()) return
        WakeWordCoordinator.activateConversationWindow()
        val robotId = ensureActiveOrPhoneSession()
        viewModelScope.launch {
            routeMessage(robotId, text, speakOutput = true)
        }
    }

    fun sendDraft() {
        val robotId = ensureActiveOrPhoneSession()
        val text = controls.value.draftMessage.trim()
        if (text.isEmpty()) return
        WakeWordCoordinator.activateConversationWindow()
        controls.update { it.copy(draftMessage = "") }
        viewModelScope.launch {
            routeMessage(robotId, text, speakOutput = true)
        }
    }

    fun sendQuickCommand(commandText: String) {
        val robotId = uiState.value.activeRobot?.robotId ?: return
        viewModelScope.launch {
            routeMessage(robotId, commandText, speakOutput = false)
        }
    }

    fun triggerEmergencyStop() {
        val robotId = uiState.value.activeRobot?.robotId ?: return
        audioPipeline.bargeIn(robotId, reason = "emergency_stop_button")
        viewModelScope.launch {
            routeMessage(robotId, "stop", speakOutput = false)
        }
    }

    fun triggerBargeIn() {
        val robotId = uiState.value.activeRobot?.robotId ?: return
        audioPipeline.bargeIn(robotId, reason = "manual_barge_in")
        conversationRouter.cancelActiveGeneration(robotId)
    }

    fun clearActiveRobotContext() {
        val robotId = uiState.value.activeRobot?.robotId ?: return
        robotManager.clearContext(robotId)
        controls.update { it.copy(lastEventBanner = "Cleared isolated context for $robotId") }
    }

    private suspend fun routeMessage(robotId: String, text: String, speakOutput: Boolean) {
        controls.update { it.copy(isRouting = true) }
        val result = conversationRouter.route(
            ConversationInput(
                robotId = robotId,
                text = text,
                preferCloud = controls.value.preferCloud
            )
        )
        controls.update { it.copy(isRouting = false) }

        when (result) {
            is ConversationRouteResult.SafetyCommandExecuted -> {
                controls.update {
                    it.copy(
                        lastEventBanner = "SAFETY ${result.action.wireName} executed (bypassed LLM: ${result.bypassedLlmQueue})"
                    )
                }
            }

            is ConversationRouteResult.AllowlistedCommandExecuted -> {
                controls.update {
                    it.copy(lastEventBanner = "Action ${result.action.wireName} dispatched=${result.dispatched}")
                }
            }

            is ConversationRouteResult.AiReply -> {
                val banner = if (result.fallbackUsed) {
                    "Mode: ${result.executionMode.name} (fallback: ${result.fallbackReason})"
                } else {
                    "Mode: ${result.executionMode.name}"
                }
                controls.update { it.copy(lastEventBanner = banner) }
                if (speakOutput) {
                    val wsConnected = webSocketClient.connectionState.value == WebSocketConnectionState.CONNECTED
                    val desiredSink = controls.value.audioSink
                    val effectiveSink = if (desiredSink == AudioSink.ROBOT_SPEAKER_WIFI && !wsConnected) {
                        controls.update {
                            it.copy(lastEventBanner = "$banner • Robot offline, speaking via Phone Speaker")
                        }
                        AudioSink.PHONE_SPEAKER
                    } else {
                        desiredSink
                    }
                    if (audioPipeline.activeRouting.value?.robotId != robotId ||
                        audioPipeline.activeRouting.value?.sink != effectiveSink
                    ) {
                        applyAudioRouting(robotId, controls.value.audioSource, effectiveSink)
                    }
                    audioPipeline.speakResponse(robotId, result.text)
                }
            }

            is ConversationRouteResult.Failed -> {
                controls.update { it.copy(lastEventBanner = "Route failed: ${result.errorMessage}") }
            }
        }
    }
}
