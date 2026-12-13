package com.buddy.mobile.feature.settings

import androidx.lifecycle.ViewModel
import com.buddy.mobile.ai.audio.AudioSink
import com.buddy.mobile.ai.audio.AudioSource
import com.buddy.mobile.core.common.BuddyLanguage
import com.buddy.mobile.core.common.BuddyTraceBus
import com.buddy.mobile.core.common.TraceCategory
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.StateFlow
import javax.inject.Inject

@HiltViewModel
class SettingsViewModel @Inject constructor(
    private val settingsRepository: SettingsRepository
) : ViewModel() {

    val settings: StateFlow<BuddySettings> = settingsRepository.settings

    fun setDefaultAudioSource(source: AudioSource) {
        settingsRepository.update { it.copy(defaultAudioSource = source) }
    }

    fun setDefaultAudioSink(sink: AudioSink) {
        settingsRepository.update { it.copy(defaultAudioSink = sink) }
    }

    fun setLanguage(language: BuddyLanguage) {
        settingsRepository.update { it.copy(language = language) }
        BuddyTraceBus.record(
            category = TraceCategory.SYSTEM,
            title = "Voice & AI language switched",
            detail = "${language.displayName} (${language.tag})"
        )
    }

    fun setEnableWakeWord(enabled: Boolean) {
        settingsRepository.update { it.copy(enableWakeWord = enabled) }
        BuddyTraceBus.record(
            category = TraceCategory.SYSTEM,
            title = "Wake word \"Buddy\" ${if (enabled) "enabled" else "disabled"}",
            detail = if (enabled) "Requires saying 'Buddy' to start conversation" else "Open-mic continuous mode"
        )
    }

    fun setEnableWebSearchGrounding(enabled: Boolean) {
        settingsRepository.update { it.copy(enableWebSearchGrounding = enabled) }
    }

    fun setEnableLaptopTraceStream(enabled: Boolean) {
        settingsRepository.update { it.copy(enableLaptopTraceStream = enabled) }
    }

    fun setLaptopTraceUrl(url: String) {
        settingsRepository.update { it.copy(laptopTraceUrl = url.trim()) }
    }

    fun sendTestTrace() {
        BuddyTraceBus.record(
            category = TraceCategory.SYSTEM,
            title = "Manual trace ping from phone",
            detail = "Target collector=${settings.value.laptopTraceUrl}"
        )
    }

    fun setStreamRawAudioToCloud(enabled: Boolean) {
        settingsRepository.update { it.copy(streamRawAudioToCloud = enabled) }
    }

    fun setEnableGeminiLive(enabled: Boolean) {
        settingsRepository.update { it.copy(enableGeminiLiveWhenAuthorized = enabled) }
    }

    fun setWifiOnlyDownloads(enabled: Boolean) {
        settingsRepository.update { it.copy(wifiOnlyModelDownloads = enabled) }
    }

    fun setAllowDevPlaintextWs(enabled: Boolean) {
        settingsRepository.update { it.copy(allowDevPlaintextWs = enabled) }
    }
}
