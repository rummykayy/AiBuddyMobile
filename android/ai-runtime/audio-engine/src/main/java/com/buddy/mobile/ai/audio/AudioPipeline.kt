package com.buddy.mobile.ai.audio

import com.buddy.mobile.connectivity.protocol.BinaryAudioFrame
import com.buddy.mobile.core.common.BuddyLimits
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.ByteArrayOutputStream
import java.util.concurrent.atomic.AtomicLong
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Coordinates explicit audio routing (Robot Mic/Speaker over Wi-Fi vs Phone Mic/Speaker),
 * frame-level VAD, on-device STT/TTS, jitter buffering, and low-latency barge-in cancellation.
 */
@Singleton
class AudioPipeline(
    private val vad: VoiceActivityDetector,
    private val sttEngine: SpeechToTextEngine,
    private val ttsEngine: TextToSpeechEngine,
    private val jitterBuffer: AudioJitterBuffer = BoundedAudioJitterBuffer(),
    dispatcher: CoroutineDispatcher = Dispatchers.Default
) {
    @Inject
    constructor(
        vad: VoiceActivityDetector,
        sttEngine: SpeechToTextEngine,
        ttsEngine: TextToSpeechEngine
    ) : this(vad, sttEngine, ttsEngine, BoundedAudioJitterBuffer(), Dispatchers.Default)

    private val scope = CoroutineScope(SupervisorJob() + dispatcher)
    private val utteranceLock = Any()
    private val utteranceBuffer = ByteArrayOutputStream()
    private val outboundSequence = AtomicLong(0L)

    private val _activeRouting = MutableStateFlow<AudioRoutingConfig?>(null)
    val activeRouting: StateFlow<AudioRoutingConfig?> = _activeRouting.asStateFlow()

    private val _state = MutableStateFlow(AudioPipelineState.IDLE)
    val state: StateFlow<AudioPipelineState> = _state.asStateFlow()

    private val _events = MutableSharedFlow<AudioPipelineEvent>(
        extraBufferCapacity = 512,
        onBufferOverflow = BufferOverflow.DROP_OLDEST
    )
    val events: Flow<AudioPipelineEvent> = _events.asSharedFlow()

    @Volatile private var activeSpeechJob: Job? = null

    /**
     * Explicitly configures audio source and sink for a single active robot stream
     * (enforcing [BuddyLimits.MAX_ACTIVE_AUDIO_STREAMS] == 1).
     */
    fun configureRouting(config: AudioRoutingConfig) {
        val current = _activeRouting.value
        if (current != null && current.robotId != config.robotId) {
            // Only 1 active audio stream at a time; cleanly stop prior robot stream.
            stopStream()
        }
        check(BuddyLimits.MAX_ACTIVE_AUDIO_STREAMS == 1)
        vad.reset()
        jitterBuffer.clear()
        synchronized(utteranceLock) {
            utteranceBuffer.reset()
        }
        _activeRouting.value = config
        setState(AudioPipelineState.LISTENING)
    }

    fun stopStream() {
        activeSpeechJob?.cancel()
        activeSpeechJob = null
        ttsEngine.stop()
        vad.reset()
        jitterBuffer.clear()
        synchronized(utteranceLock) {
            utteranceBuffer.reset()
        }
        _activeRouting.value = null
        setState(AudioPipelineState.IDLE)
    }

    /**
     * Ingests a binary audio frame received from a robot over Wi-Fi WebSocket.
     * Ignored unless active routing explicitly targets [robotId] with [AudioSource.ROBOT_MIC_WIFI].
     */
    suspend fun ingestRobotAudioFrame(robotId: String, frame: BinaryAudioFrame) {
        val routing = _activeRouting.value ?: return
        if (routing.robotId != robotId || routing.source != AudioSource.ROBOT_MIC_WIFI) {
            return
        }
        processIncomingPcm(robotId, frame.audioBytes, forceFinalize = frame.isLastFrame, routing = routing)
    }

    /**
     * Ingests raw PCM-16 audio captured from the Android phone microphone.
     * Ignored unless active routing explicitly targets [robotId] with [AudioSource.PHONE_MIC].
     */
    suspend fun ingestPhoneAudioFrame(
        robotId: String,
        pcmBytes: ByteArray,
        isLastFrame: Boolean = false
    ) {
        val routing = _activeRouting.value ?: return
        if (routing.robotId != robotId || routing.source != AudioSource.PHONE_MIC) {
            return
        }
        processIncomingPcm(robotId, pcmBytes, forceFinalize = isLastFrame, routing = routing)
    }

    private suspend fun processIncomingPcm(
        robotId: String,
        pcmBytes: ByteArray,
        forceFinalize: Boolean,
        routing: AudioRoutingConfig
    ) {
        val decision = vad.processPcm16Frame(pcmBytes)
        _events.tryEmit(AudioPipelineEvent.VadEvent(robotId, decision))

        if (decision.type == VadEventType.SPEECH_START && _state.value == AudioPipelineState.SPEAKING) {
            bargeIn(robotId, reason = "vad_speech_interrupt")
        }

        var reachedMaxCap = false
        if (decision.speechActive || decision.type == VadEventType.SPEECH_START) {
            synchronized(utteranceLock) {
                if (utteranceBuffer.size() < MAX_UTTERANCE_BYTES) {
                    utteranceBuffer.write(pcmBytes)
                }
                reachedMaxCap = utteranceBuffer.size() >= MAX_UTTERANCE_BYTES
            }
        }

        if (decision.type == VadEventType.SPEECH_END || forceFinalize || reachedMaxCap) {
            val capturedAudio = synchronized(utteranceLock) {
                val bytes = utteranceBuffer.toByteArray()
                utteranceBuffer.reset()
                bytes
            }
            if (capturedAudio.isNotEmpty()) {
                setState(AudioPipelineState.TRANSCRIBING)
                val transcriptResult = sttEngine.transcribeUtterance(capturedAudio, routing.format)
                transcriptResult.fold(
                    onSuccess = { text ->
                        if (text.isNotBlank()) {
                            _events.tryEmit(AudioPipelineEvent.TranscriptReady(robotId, text, isFinal = true))
                        }
                    },
                    onFailure = { error ->
                        _events.tryEmit(
                            AudioPipelineEvent.StreamError(
                                robotId,
                                error.message ?: "Speech transcription failed"
                            )
                        )
                    }
                )
                if (_activeRouting.value != null && _state.value == AudioPipelineState.TRANSCRIBING) {
                    setState(AudioPipelineState.LISTENING)
                }
            }
        }
    }

    /**
     * Synthesizes and plays back [text] on the configured [AudioSink] (Phone speaker or Robot speaker over Wi-Fi).
     * Cancels any prior active playback and supports immediate [bargeIn] interruption.
     */
    fun speakResponse(robotId: String, text: String): Job? {
        val routing = _activeRouting.value ?: return null
        if (routing.robotId != robotId || text.isBlank()) return null

        activeSpeechJob?.cancel()
        ttsEngine.stop()
        jitterBuffer.clear()

        val job = scope.launch {
            setState(AudioPipelineState.SPEAKING)
            when (routing.sink) {
                AudioSink.PHONE_SPEAKER -> {
                    val result = ttsEngine.speakLocally(text)
                    if (!isActive) return@launch
                    result.onFailure { err ->
                        _events.tryEmit(AudioPipelineEvent.StreamError(robotId, err.message ?: "Local TTS failed"))
                    }
                }

                AudioSink.ROBOT_SPEAKER_WIFI -> {
                    val synthResult = ttsEngine.synthesizeToPcm(text, routing.format)
                    if (!isActive) return@launch
                    synthResult.fold(
                        onSuccess = { pcmBytes ->
                            emitChunkedRobotFrames(robotId, pcmBytes, routing.format)
                        },
                        onFailure = { err ->
                            _events.tryEmit(
                                AudioPipelineEvent.StreamError(robotId, err.message ?: "Robot TTS synthesis failed")
                            )
                        }
                    )
                }
            }
            if (isActive && _activeRouting.value?.robotId == robotId) {
                setState(AudioPipelineState.LISTENING)
            }
        }
        activeSpeechJob = job
        return job
    }

    /**
     * Immediately interrupts active TTS playback, clears jitter & utterance buffers, and emits [AudioPipelineEvent.BargeInTriggered].
     */
    fun bargeIn(robotId: String, reason: String = "user_barge_in") {
        activeSpeechJob?.cancel()
        activeSpeechJob = null
        ttsEngine.stop()
        jitterBuffer.clear()
        synchronized(utteranceLock) {
            utteranceBuffer.reset()
        }
        setState(AudioPipelineState.BARGE_IN_INTERRUPTED)
        _events.tryEmit(AudioPipelineEvent.BargeInTriggered(robotId, reason))
        if (_activeRouting.value?.robotId == robotId) {
            setState(AudioPipelineState.LISTENING)
        }
    }

    fun pendingJitterFramesCount(): Int = jitterBuffer.size()

    private suspend fun emitChunkedRobotFrames(
        robotId: String,
        pcmBytes: ByteArray,
        format: AudioFormatConfig
    ) {
        if (pcmBytes.isEmpty()) return
        val frameSize = format.bytesPerFrame
        val streamIdHash = robotId.hashCode()
        var offset = 0
        var frameIdx = 0L

        while (offset < pcmBytes.size && currentCoroutineContext().isActive) {
            val end = minOf(offset + frameSize, pcmBytes.size)
            val chunk = pcmBytes.copyOfRange(offset, end)
            val isLast = end >= pcmBytes.size
            jitterBuffer.push(chunk)
            val buffered = jitterBuffer.pop() ?: chunk
            val frame = BinaryAudioFrame(
                flags = if (isLast) BinaryAudioFrame.FLAG_LAST_FRAME else 0,
                streamIdHash = streamIdHash,
                sequence = outboundSequence.incrementAndGet(),
                timestampMs = frameIdx * format.frameDurationMs,
                audioBytes = buffered
            )
            _events.emit(AudioPipelineEvent.OutboundRobotAudioFrame(robotId, frame))
            offset = end
            frameIdx++
            if (!isLast && currentCoroutineContext().isActive) {
                delay(format.frameDurationMs.toLong())
            }
        }
    }

    private fun setState(newState: AudioPipelineState) {
        _state.value = newState
        _events.tryEmit(AudioPipelineEvent.StateChanged(newState))
    }

    private companion object {
        private const val MAX_UTTERANCE_BYTES = 16_000 * 2 * 15
    }
}
