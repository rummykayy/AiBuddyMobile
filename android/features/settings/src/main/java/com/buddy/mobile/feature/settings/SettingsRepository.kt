package com.buddy.mobile.feature.settings

import com.buddy.mobile.ai.audio.AudioSink
import com.buddy.mobile.ai.audio.AudioSource
import com.buddy.mobile.core.common.BuddyLanguage
import com.buddy.mobile.core.common.BuddyRuntimeConfig
import com.buddy.mobile.core.common.MaviRobotMode
import com.buddy.mobile.core.common.WakeWordCoordinator
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import javax.inject.Inject
import javax.inject.Singleton

data class BuddySettings(
    val defaultAudioSource: AudioSource = AudioSource.ROBOT_MIC_WIFI,
    val defaultAudioSink: AudioSink = AudioSink.ROBOT_SPEAKER_WIFI,
    val language: BuddyLanguage = BuddyLanguage.ENGLISH,
    val enableWakeWord: Boolean = true,
    val robotMode: MaviRobotMode = MaviRobotMode.COMPANION,
    val cameraUrl: String = "",
    val enableWebSearchGrounding: Boolean = true,
    val enableLaptopTraceStream: Boolean = false,
    val laptopTraceUrl: String = "http://192.168.18.9:8787",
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
        _settings.update { cur ->
            val next = transform(cur)
            BuddyRuntimeConfig.update {
                it.copy(
                    language = next.language,
                    enableWebSearchGrounding = next.enableWebSearchGrounding,
                    enableLaptopTraceStream = next.enableLaptopTraceStream,
                    laptopTraceUrl = next.laptopTraceUrl,
                    enableWakeWord = next.enableWakeWord,
                    robotMode = next.robotMode,
                    cameraUrl = next.cameraUrl
                )
            }
            if (!next.enableWakeWord) {
                WakeWordCoordinator.disarmToWakeWord()
            }
            next
        }
    }
}
