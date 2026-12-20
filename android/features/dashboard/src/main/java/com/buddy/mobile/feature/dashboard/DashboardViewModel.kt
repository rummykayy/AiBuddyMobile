package com.buddy.mobile.feature.dashboard

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.buddy.mobile.ai.audio.AudioPipeline
import com.buddy.mobile.ai.audio.AudioPipelineState
import com.buddy.mobile.ai.audio.AudioRoutingConfig
import com.buddy.mobile.ai.conversation.ConversationInput
import com.buddy.mobile.ai.conversation.ConversationRouter
import com.buddy.mobile.ai.conversation.RobotManager
import com.buddy.mobile.ai.conversation.RobotSessionState
import com.buddy.mobile.core.common.BuddyLanguage
import com.buddy.mobile.core.common.BuddyLimits
import com.buddy.mobile.core.common.BuddyRuntimeConfig
import com.buddy.mobile.core.common.BuddyTraceBus
import com.buddy.mobile.core.common.BuddyTraceEvent
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale
import javax.inject.Inject

data class DashboardUiState(
    val robots: List<RobotSessionState> = emptyList(),
    val activeRobotId: String? = null,
    val maxRobots: Int = BuddyLimits.MAX_PAIRED_ROBOTS,
    val audioState: AudioPipelineState = AudioPipelineState.IDLE,
    val activeAudioRouting: AudioRoutingConfig? = null,
    val language: BuddyLanguage = BuddyLanguage.ENGLISH,
    val webGroundingEnabled: Boolean = true,
    val laptopTraceUrl: String = "",
    val recentTraceCount: Int = 0,
    val latestTrace: BuddyTraceEvent? = null,
    val currentDateLabel: String = "",
    val statusBanner: String? = null
)

@HiltViewModel
class DashboardViewModel @Inject constructor(
    private val robotManager: RobotManager,
    private val audioPipeline: AudioPipeline,
    private val conversationRouter: ConversationRouter
) : ViewModel() {

    private val statusBanner = MutableStateFlow<String?>(null)

    private val baseFlow = combine(
        robotManager.robots,
        robotManager.activeRobotId,
        audioPipeline.state,
        audioPipeline.activeRouting,
        statusBanner
    ) { robotsMap, activeId, audioState, routing, banner ->
        DashboardUiState(
            robots = robotsMap.values.toList(),
            activeRobotId = activeId,
            audioState = audioState,
            activeAudioRouting = routing,
            statusBanner = banner
        )
    }

    val uiState: StateFlow<DashboardUiState> = combine(
        baseFlow,
        BuddyRuntimeConfig.prefs,
        BuddyTraceBus.history
    ) { base, prefs, traces ->
        val dateStr = ZonedDateTime.now()
            .format(DateTimeFormatter.ofPattern("EEE, MMM d, yyyy", Locale.ENGLISH))
        base.copy(
            language = prefs.language,
            webGroundingEnabled = prefs.enableWebSearchGrounding,
            laptopTraceUrl = if (prefs.enableLaptopTraceStream) prefs.laptopTraceUrl else "Paused",
            recentTraceCount = traces.size,
            latestTrace = traces.lastOrNull(),
            currentDateLabel = dateStr
        )
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5_000),
        initialValue = DashboardUiState()
    )

    fun toggleLanguage() {
        val next = if (BuddyRuntimeConfig.prefs.value.language == BuddyLanguage.ENGLISH) {
            BuddyLanguage.TAMIL
        } else {
            BuddyLanguage.ENGLISH
        }
        BuddyRuntimeConfig.update { it.copy(language = next) }
        statusBanner.value = "Voice & AI language switched to ${next.displayName} (${next.nativeName})"
    }

    fun selectActiveRobot(robotId: String) {
        robotManager.selectActiveRobot(robotId).fold(
            onSuccess = { session ->
                statusBanner.value = "Switched active robot to ${session.displayName}"
            },
            onFailure = { err ->
                statusBanner.value = err.message
            }
        )
    }

    fun sendRobotCommand(robotId: String, commandText: String) {
        viewModelScope.launch {
            conversationRouter.route(ConversationInput(robotId = robotId, text = commandText))
            statusBanner.value = "Car command '$commandText' sent to $robotId"
        }
    }

    fun triggerEmergencyStop(robotId: String) {
        viewModelScope.launch {
            audioPipeline.bargeIn(robotId, reason = "dashboard_emergency_stop")
            conversationRouter.route(ConversationInput(robotId = robotId, text = "stop"))
            statusBanner.value = "Emergency STOP dispatched to $robotId (LLM queue bypassed)"
        }
    }

    fun unpairRobot(robotId: String) {
        if (audioPipeline.activeRouting.value?.robotId == robotId) {
            audioPipeline.stopStream()
        }
        robotManager.unpairRobot(robotId)
        statusBanner.value = "Unpaired $robotId"
    }
}
