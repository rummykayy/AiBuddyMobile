package com.buddy.mobile.feature.settings

import com.buddy.mobile.ai.audio.AudioSink
import com.buddy.mobile.ai.audio.AudioSource
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import javax.inject.Inject
import javax.inject.Singleton

data class BuddySettings(
    val defaultAudioSource: AudioSource = AudioSource.ROBOT_MIC_WIFI,
    val defaultAudioSink: AudioSink = AudioSink.ROBOT_SPEAKER_WIFI,
    val streamRawAudioToCloud: Boolean = false,
    val enableGeminiLiveWhenAuthorized: Boolean = true,
    val wifiOnlyModelDownloads: Boolean = true,
    val allowDevPlaintextWs: Boolean = false
)

@Singleton
class SettingsRepository @Inject constructor() {
    private val _settings = MutableStateFlow(BuddySettings())
    val settings: StateFlow<BuddySettings> = _settings.asStateFlow()

    fun update(transform: (BuddySettings) -> BuddySettings) {
        _settings.update(transform)
    }
}
