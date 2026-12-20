package com.buddy.mobile.ai.audio

import com.buddy.mobile.connectivity.protocol.BinaryAudioFrame

/**
 * Explicit microphone input source. Phone mic is never assumed active by default.
 */
enum class AudioSource {
    ROBOT_MIC_WIFI,
    PHONE_MIC
}

/**
 * Explicit speaker output sink.
 */
enum class AudioSink {
    ROBOT_SPEAKER_WIFI,
    PHONE_SPEAKER
}

/**
 * Reference PCM format contract for ESP32-S3 Mini and Android local audio stages.
 */
data class AudioFormatConfig(
    val sampleRateHz: Int = 16_000,
    val channels: Int = 1,
    val bitsPerSample: Int = 16,
    val frameDurationMs: Int = 20,
    val languageTag: String = "en-US",
    val codec: String = "pcm_s16le"
) {
    init {
        require(sampleRateHz > 0) { "sampleRateHz must be positive" }
        require(channels == 1 || channels == 2) { "channels must be 1 or 2" }
        require(bitsPerSample == 16) { "Only 16-bit PCM is supported" }
        require(frameDurationMs > 0) { "frameDurationMs must be positive" }
    }

    val samplesPerFrame: Int
        get() = (sampleRateHz * frameDurationMs) / 1000

    val bytesPerFrame: Int
        get() = samplesPerFrame * channels * (bitsPerSample / 8)
}

/**
 * Explicit per-robot audio routing & privacy configuration.
 */
data class AudioRoutingConfig(
    val robotId: String,
    val source: AudioSource,
    val sink: AudioSink,
    val allowCloudAudioStreaming: Boolean = false,
    val format: AudioFormatConfig = AudioFormatConfig()
) {
    init {
        require(robotId.isNotBlank()) { "robotId must not be blank" }
    }
}

enum class AudioPipelineState {
    IDLE,
    LISTENING,
    TRANSCRIBING,
    SPEAKING,
    BARGE_IN_INTERRUPTED
}

sealed interface AudioPipelineEvent {
    data class StateChanged(val state: AudioPipelineState) : AudioPipelineEvent
    data class VadEvent(val robotId: String, val decision: VadDecision) : AudioPipelineEvent
    data class TranscriptReady(
        val robotId: String, val text: String, val isFinal: Boolean,
        val speechStartedAtMs: Long? = null
    ) : AudioPipelineEvent
    data class BargeInTriggered(val robotId: String, val reason: String) : AudioPipelineEvent
    data class OutboundRobotAudioFrame(val robotId: String, val frame: BinaryAudioFrame) : AudioPipelineEvent
    data class StreamError(val robotId: String, val message: String) : AudioPipelineEvent
}
