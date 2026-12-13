package com.buddy.mobile.ai.audio

import kotlin.math.sqrt

enum class VadEventType {
    SILENCE,
    SPEECH_START,
    SPEECH_ACTIVE,
    SPEECH_END
}

data class VadDecision(
    val type: VadEventType,
    val rmsEnergy: Double,
    val speechActive: Boolean
)

/**
 * Frame-level local Voice Activity Detector for utterance segmentation and barge-in.
 */
interface VoiceActivityDetector {
    fun processPcm16Frame(pcmBytes: ByteArray): VadDecision
    fun reset()
}

/**
 * Lightweight deterministic PCM-16 RMS energy VAD with hysteresis (start confirmation + hangover).
 */
class EnergyFrameVadDetector(
    private val speechRmsThreshold: Double = 220.0,
    private val startTriggerFrames: Int = 2,
    private val hangoverSilenceFrames: Int = 25
) : VoiceActivityDetector {
    init {
        require(speechRmsThreshold > 0.0) { "speechRmsThreshold must be positive" }
        require(startTriggerFrames >= 1) { "startTriggerFrames must be >= 1" }
        require(hangoverSilenceFrames >= 1) { "hangoverSilenceFrames must be >= 1" }
    }

    private var speechActive: Boolean = false
    private var consecutiveSpeechFrames: Int = 0
    private var consecutiveSilenceFrames: Int = 0

    override fun processPcm16Frame(pcmBytes: ByteArray): VadDecision {
        val rms = computePcm16Rms(pcmBytes)
        val isFrameSpeech = rms >= speechRmsThreshold

        if (!speechActive) {
            if (isFrameSpeech) {
                consecutiveSpeechFrames++
                if (consecutiveSpeechFrames >= startTriggerFrames) {
                    speechActive = true
                    consecutiveSilenceFrames = 0
                    return VadDecision(VadEventType.SPEECH_START, rms, speechActive = true)
                }
            } else {
                consecutiveSpeechFrames = 0
            }
            return VadDecision(VadEventType.SILENCE, rms, speechActive = false)
        } else {
            if (isFrameSpeech) {
                consecutiveSilenceFrames = 0
                return VadDecision(VadEventType.SPEECH_ACTIVE, rms, speechActive = true)
            } else {
                consecutiveSilenceFrames++
                if (consecutiveSilenceFrames >= hangoverSilenceFrames) {
                    speechActive = false
                    consecutiveSpeechFrames = 0
                    consecutiveSilenceFrames = 0
                    return VadDecision(VadEventType.SPEECH_END, rms, speechActive = false)
                }
                return VadDecision(VadEventType.SPEECH_ACTIVE, rms, speechActive = true)
            }
        }
    }

    override fun reset() {
        speechActive = false
        consecutiveSpeechFrames = 0
        consecutiveSilenceFrames = 0
    }

    companion object {
        fun computePcm16Rms(pcmBytes: ByteArray): Double {
            val sampleCount = pcmBytes.size / 2
            if (sampleCount <= 0) return 0.0
            var sumSquares = 0.0
            var i = 0
            while (i + 1 < pcmBytes.size) {
                val low = pcmBytes[i].toInt() and 0xFF
                val high = pcmBytes[i + 1].toInt()
                val sample = (high shl 8) or low
                val d = sample.toDouble()
                sumSquares += d * d
                i += 2
            }
            return sqrt(sumSquares / sampleCount)
        }
    }
}
