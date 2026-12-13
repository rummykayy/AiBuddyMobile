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

    /** Current adaptive ambient noise floor (RMS), or 0.0 when the detector does not track one. */
    val noiseFloorEstimate: Double get() = 0.0

    /**
     * Feedback from the pipeline that an utterance the VAD flagged as speech was actually ambient noise
     * (STT found nothing). Detectors should raise their noise floor so the same noise stops triggering.
     */
    fun reportNoSpeech(meanRms: Double) {}
}

/**
 * Lightweight deterministic PCM-16 RMS energy VAD with hysteresis (start confirmation + hangover).
 */
class EnergyFrameVadDetector(
    private val speechRmsThreshold: Double = 250.0,
    private val startTriggerFrames: Int = 2,
    private val hangoverSilenceFrames: Int = 25,
    private val adaptiveNoiseFloor: Boolean = false
) : VoiceActivityDetector {
    init {
        require(speechRmsThreshold > 0.0) { "speechRmsThreshold must be positive" }
        require(startTriggerFrames >= 1) { "startTriggerFrames must be >= 1" }
        require(hangoverSilenceFrames >= 1) { "hangoverSilenceFrames must be >= 1" }
    }

    private var speechActive: Boolean = false
    private var consecutiveSpeechFrames: Int = 0
    private var consecutiveSilenceFrames: Int = 0
    private var frameCounter: Int = 0
    private var noiseFloorRms: Double = 600.0
    private var noiseFloorSeeded: Boolean = false

    val currentNoiseFloor: Double get() = noiseFloorRms

    override val noiseFloorEstimate: Double get() = if (adaptiveNoiseFloor) noiseFloorRms else 0.0

    override fun reportNoSpeech(meanRms: Double) {
        if (!adaptiveNoiseFloor || meanRms <= 0.0) return
        noiseFloorRms = maxOf(noiseFloorRms, meanRms).coerceIn(150.0, NOISE_FLOOR_MAX)
        noiseFloorSeeded = true
    }

    override fun processPcm16Frame(pcmBytes: ByteArray): VadDecision {
        val rms = computePcm16Rms(pcmBytes)
        frameCounter++

        if (adaptiveNoiseFloor) {
            // Skip initial 100ms (5 frames) while ESP32 DC high-pass filter settles
            if (frameCounter <= 5) {
                return VadDecision(VadEventType.SILENCE, rms, speechActive = false)
            }
            if (!noiseFloorSeeded) {
                noiseFloorRms = rms.coerceIn(150.0, 1200.0)
                noiseFloorSeeded = true
            }
        }

        val startThreshold = if (adaptiveNoiseFloor) {
            maxOf(speechRmsThreshold, noiseFloorRms * 1.55 + 250.0)
        } else {
            speechRmsThreshold
        }
        val keepThreshold = if (adaptiveNoiseFloor) {
            maxOf(speechRmsThreshold * 0.85, noiseFloorRms * 1.25 + 150.0)
        } else {
            speechRmsThreshold
        }

        val isFrameSpeech = rms >= (if (speechActive) keepThreshold else startThreshold)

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
                if (adaptiveNoiseFloor && rms > 1.0) {
                    val clampedSample = minOf(rms, noiseFloorRms * 1.45)
                    noiseFloorRms = (noiseFloorRms * 0.93 + clampedSample * 0.07).coerceIn(150.0, NOISE_FLOOR_MAX)
                }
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
        frameCounter = 0
        noiseFloorSeeded = false
    }

    companion object {
        const val NOISE_FLOOR_MAX: Double = 1600.0

        fun computeDiffRatio(pcmBytes: ByteArray): Double {
            val sampleCount = pcmBytes.size / 2
            if (sampleCount <= 1) return 0.0
            var sumSq = 0.0
            var diffSq = 0.0
            var prev = 0.0
            var idx = 0
            var sIdx = 0
            while (idx + 1 < pcmBytes.size) {
                val low = pcmBytes[idx].toInt() and 0xFF
                val high = pcmBytes[idx + 1].toInt()
                val cur = ((high shl 8) or low).toDouble()
                sumSq += cur * cur
                if (sIdx > 0) {
                    val d = cur - prev
                    diffSq += d * d
                }
                prev = cur
                idx += 2
                sIdx++
            }
            if (sumSq <= 1.0) return 0.0
            return sqrt(diffSq / (sampleCount - 1)) / sqrt(sumSq / sampleCount)
        }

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
