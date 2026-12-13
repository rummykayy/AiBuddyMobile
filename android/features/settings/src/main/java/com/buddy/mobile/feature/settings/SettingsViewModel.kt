package com.buddy.mobile.feature.settings

import androidx.lifecycle.ViewModel
import com.buddy.mobile.ai.audio.AudioSink
import com.buddy.mobile.ai.audio.AudioSource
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
