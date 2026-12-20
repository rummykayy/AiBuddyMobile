package com.buddy.mobile.ai.audio

import com.buddy.mobile.connectivity.protocol.BinaryAudioFrame
import com.buddy.mobile.core.common.BuddyLimits
import com.buddy.mobile.core.common.BuddyTraceBus
import com.buddy.mobile.core.common.TraceCategory
import com.buddy.mobile.core.common.TraceLevel
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.ByteArrayOutputStream
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Coordinates explicit audio routing (Robot Mic/Speaker over Wi-Fi vs Phone Mic/Speaker),
 * frame-level VAD, streaming on-device STT/TTS, optional Opus framing, jitter buffering,
 * and low-latency barge-in cancellation.
 */
@Singleton
class AudioPipeline(
    private val vad: VoiceActivityDetector,
    private val sttEngine: SpeechToTextEngine,
    private val ttsEngine: TextToSpeechEngine,
    private val jitterBuffer: AudioJitterBuffer = BoundedAudioJitterBuffer(),
    dispatcher: CoroutineDispatcher = Dispatchers.Default,
    private val opusCodec: BuddyAudioCodec = AndroidMediaCodecOpusCodec()
) {
    @Inject
    constructor(
        vad: VoiceActivityDetector,
        sttEngine: SpeechToTextEngine,
        ttsEngine: TextToSpeechEngine
    ) : this(
        vad = vad,
        sttEngine = sttEngine,
        ttsEngine = ttsEngine,
        jitterBuffer = BoundedAudioJitterBuffer(),
        dispatcher = Dispatchers.Default,
        opusCodec = AndroidMediaCodecOpusCodec()
    )

    constructor(
        vad: VoiceActivityDetector,
        sttEngine: SpeechToTextEngine,
        ttsEngine: TextToSpeechEngine,
        jitterBuffer: AudioJitterBuffer,
        dispatcher: CoroutineDispatcher
    ) : this(
        vad = vad,
        sttEngine = sttEngine,
        ttsEngine = ttsEngine,
        jitterBuffer = jitterBuffer,
        dispatcher = dispatcher,
        opusCodec = AndroidMediaCodecOpusCodec()
    )

    private val scope = CoroutineScope(SupervisorJob() + dispatcher)
    private val utteranceLock = Any()
    private val utteranceBuffer = ByteArrayOutputStream()
    private val preRollFrames = ArrayDeque<ByteArray>(PRE_ROLL_LIMIT)
    private val fallbackSessionBuffer = ByteArrayOutputStream()
    private val utteranceFrameRms = ArrayList<Double>()
    private val utteranceFrameDiffRatios = ArrayList<Double>()
    private val outboundSequence = AtomicLong(0L)
    private var fallbackPeakRms = 0.0

    @Volatile
    private var activeStreamingStt: StreamingSpeechSession? = null

    private var utteranceStartedAtMs: Long? = null
    private data class QueuedUtterance(
        val startedAtMs: Long?,
        val robotId: String,
        val pcmBytes: ByteArray,
        val forceFinalize: Boolean,
        val routing: AudioRoutingConfig,
        val meanRms: Double,
        val streamingSession: StreamingSpeechSession? = null
    )

    private val pendingUtterance = AtomicReference<QueuedUtterance?>(null)

    private val _activeRouting = MutableStateFlow<AudioRoutingConfig?>(null)
    val activeRouting: StateFlow<AudioRoutingConfig?> = _activeRouting.asStateFlow()

    private val _state = MutableStateFlow(AudioPipelineState.IDLE)
    val state: StateFlow<AudioPipelineState> = _state.asStateFlow()

    private val _isMicMuted = MutableStateFlow(false)
    val isMicMuted: StateFlow<Boolean> = _isMicMuted.asStateFlow()

    private val _events = MutableSharedFlow<AudioPipelineEvent>(
        extraBufferCapacity = 512,
        onBufferOverflow = BufferOverflow.DROP_OLDEST
    )
    val events: Flow<AudioPipelineEvent> = _events.asSharedFlow()

    @Volatile private var activeSpeechJob: Job? = null
    private val sttInFlight = AtomicBoolean(false)

    /**
     * Explicitly configures audio source and sink for a single active robot stream
     * (enforcing [BuddyLimits.MAX_ACTIVE_AUDIO_STREAMS] == 1).
     */
    fun configureRouting(config: AudioRoutingConfig) {
        val current = _activeRouting.value
        if (current != null && current.robotId != config.robotId) {
            stopStream()
        }
        check(BuddyLimits.MAX_ACTIVE_AUDIO_STREAMS == 1)
        activeStreamingStt?.cancel()
        activeStreamingStt = null
        vad.reset()
        jitterBuffer.clear()
        synchronized(utteranceLock) {
            utteranceBuffer.reset()
            utteranceStartedAtMs = null
            preRollFrames.clear()
            fallbackSessionBuffer.reset()
            utteranceFrameRms.clear()
            utteranceFrameDiffRatios.clear()
            fallbackPeakRms = 0.0
        }
        pendingUtterance.set(null)
        _activeRouting.value = config
        setState(AudioPipelineState.LISTENING)
        BuddyTraceBus.record(
            category = TraceCategory.AUDIO_MIC,
            title = "Audio routing configured",
            detail = "${config.source.name} -> ${config.sink.name} (${config.format.languageTag}, codec=${config.format.codec})",
            robotId = config.robotId
        )
    }

    fun setMicMuted(muted: Boolean) {
        if (_isMicMuted.value == muted) return
        _isMicMuted.value = muted
        if (muted) {
            activeStreamingStt?.cancel()
            activeStreamingStt = null
            vad.reset()
            synchronized(utteranceLock) {
                utteranceBuffer.reset()
                utteranceStartedAtMs = null
                preRollFrames.clear()
                fallbackSessionBuffer.reset()
                utteranceFrameRms.clear()
                utteranceFrameDiffRatios.clear()
                fallbackPeakRms = 0.0
            }
            pendingUtterance.set(null)
            BuddyTraceBus.record(
                category = TraceCategory.AUDIO_MIC,
                title = "Microphone MUTED",
                detail = "Inbound mic gated; speaker playback unaffected",
                robotId = _activeRouting.value?.robotId ?: "local"
            )
        } else {
            BuddyTraceBus.record(
                category = TraceCategory.AUDIO_MIC,
                title = "Microphone UNMUTED",
                detail = "Listening resumed",
                robotId = _activeRouting.value?.robotId ?: "local"
            )
        }
    }

    fun stopStream() {
        activeSpeechJob?.cancel()
        activeSpeechJob = null
        activeStreamingStt?.cancel()
        activeStreamingStt = null
        ttsEngine.stop()
        vad.reset()
        jitterBuffer.clear()
        synchronized(utteranceLock) {
            utteranceBuffer.reset()
            utteranceStartedAtMs = null
            preRollFrames.clear()
            fallbackSessionBuffer.reset()
            utteranceFrameRms.clear()
            utteranceFrameDiffRatios.clear()
        }
        pendingUtterance.set(null)
        _activeRouting.value = null
        setState(AudioPipelineState.IDLE)
    }

    /**
     * Ingests a binary audio frame received from a robot over Wi-Fi WebSocket.
     * Supports both raw PCM16 and Opus (`BinaryAudioFrame.FLAG_OPUS = 0x02`).
     */
    suspend fun ingestRobotAudioFrame(robotId: String, frame: BinaryAudioFrame) {
        if (_isMicMuted.value) return
        val routing = _activeRouting.value ?: return
        if (routing.robotId != robotId || routing.source != AudioSource.ROBOT_MIC_WIFI) {
            return
        }
        val pcmBytes = if (frame.isOpus) {
            if (frame.audioBytes.isEmpty()) {
                ByteArray(0)
            } else {
                opusCodec.decodeFrame(
                    encodedBytes = frame.audioBytes,
                    sampleRateHz = routing.format.sampleRateHz,
                    channels = routing.format.channels
                ) ?: return
            }
        } else {
            frame.audioBytes
        }
        processIncomingPcm(robotId, pcmBytes, forceFinalize = frame.isLastFrame, routing = routing)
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
        if (_isMicMuted.value) return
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
        var liveSessionToFeed: StreamingSpeechSession? = null
        val preRollSnapshot = ArrayList<ByteArray>()

        synchronized(utteranceLock) {
            if (decision.rmsEnergy > fallbackPeakRms) {
                fallbackPeakRms = decision.rmsEnergy
            }
            if (pcmBytes.isNotEmpty() && fallbackSessionBuffer.size() < MAX_UTTERANCE_BYTES) {
                fallbackSessionBuffer.write(pcmBytes)
            }

            if (decision.type == VadEventType.SPEECH_START) {
                utteranceStartedAtMs = System.currentTimeMillis()
                while (preRollFrames.isNotEmpty()) {
                    val pre = preRollFrames.removeFirst()
                    preRollSnapshot.add(pre)
                    if (utteranceBuffer.size() < MAX_UTTERANCE_BYTES) {
                        utteranceBuffer.write(pre)
                    }
                }
            }
            if (decision.speechActive || decision.type == VadEventType.SPEECH_START) {
                if (utteranceBuffer.size() < MAX_UTTERANCE_BYTES) {
                    utteranceBuffer.write(pcmBytes)
                    utteranceFrameRms.add(decision.rmsEnergy)
                    if (decision.rmsEnergy >= 400.0) {
                        utteranceFrameDiffRatios.add(EnergyFrameVadDetector.computeDiffRatio(pcmBytes))
                    }
                }
                reachedMaxCap = utteranceBuffer.size() >= MAX_UTTERANCE_BYTES
            } else if (pcmBytes.isNotEmpty()) {
                if (preRollFrames.size >= PRE_ROLL_LIMIT) {
                    preRollFrames.removeFirst()
                }
                preRollFrames.addLast(pcmBytes.copyOf())
            }
        }

        // Live streaming STT: start recognizer immediately on SPEECH_START and stream live PCM frames
        if (sttEngine.supportsStreaming) {
            if (decision.type == VadEventType.SPEECH_START && activeStreamingStt == null && !sttInFlight.get()) {
                val created = sttEngine.beginStreamingSession(routing.format)
                if (created != null) {
                    activeStreamingStt = created
                    for (pre in preRollSnapshot) {
                        created.feedPcm16(pre)
                    }
                }
            }
            if (decision.speechActive || decision.type == VadEventType.SPEECH_START) {
                liveSessionToFeed = activeStreamingStt
                liveSessionToFeed?.feedPcm16(pcmBytes)
            }
        }

        if (decision.type == VadEventType.SPEECH_END || forceFinalize || reachedMaxCap) {
            var frameRmsSnapshot: List<Double> = emptyList()
            var diffRatioSnapshot: List<Double> = emptyList()
            val startedAtMs: Long?
            val capturedAudio = synchronized(utteranceLock) {
                startedAtMs = utteranceStartedAtMs
                utteranceStartedAtMs = null
                val vadBytes = utteranceBuffer.toByteArray()
                utteranceBuffer.reset()
                preRollFrames.clear()
                frameRmsSnapshot = utteranceFrameRms.toList()
                utteranceFrameRms.clear()
                diffRatioSnapshot = utteranceFrameDiffRatios.toList()
                utteranceFrameDiffRatios.clear()
                val sessionBytes = fallbackSessionBuffer.toByteArray()
                fallbackSessionBuffer.reset()
                val peak = fallbackPeakRms
                fallbackPeakRms = 0.0
                if (vadBytes.isNotEmpty()) {
                    vadBytes
                } else if (forceFinalize && routing.source == AudioSource.ROBOT_MIC_WIFI &&
                    sessionBytes.isNotEmpty() && peak >= 80.0
                ) {
                    sessionBytes
                } else {
                    ByteArray(0)
                }
            }
            val finishedStreamingSession = activeStreamingStt
            activeStreamingStt = null

            // Keep short wake phrases (320 ms at 16 kHz mono) subject to the same noise checks.
            if ((decision.type == VadEventType.SPEECH_END && capturedAudio.size >= 10_240) ||
                ((forceFinalize || reachedMaxCap) && capturedAudio.isNotEmpty())
            ) {
                var meanRms = 0.0
                if (!forceFinalize) {
                    val maxDiff = diffRatioSnapshot.maxOrNull() ?: -1.0
                    val verdict = assessSpeechLikeness(frameRmsSnapshot, vad.noiseFloorEstimate, maxDiff)
                    meanRms = verdict.meanRms
                    if (!verdict.isSpeechLike) {
                        finishedStreamingSession?.cancel()
                        if (verdict.reason == "flat_envelope") {
                            vad.reportNoSpeech(verdict.meanRms)
                        }
                        return
                    }
                }
                val item = QueuedUtterance(
                    startedAtMs = startedAtMs,
                    robotId = robotId,
                    pcmBytes = capturedAudio,
                    forceFinalize = forceFinalize,
                    routing = routing,
                    meanRms = meanRms,
                    streamingSession = finishedStreamingSession
                )
                if (!sttInFlight.compareAndSet(false, true)) {
                    pendingUtterance.getAndSet(item)?.streamingSession?.cancel()
                    return
                }
                setState(AudioPipelineState.TRANSCRIBING)
                scope.launch {
                    try {
                        var nextItem: QueuedUtterance? = item
                        while (nextItem != null) {
                            val current = nextItem
                            val sttStartMs = System.currentTimeMillis()
                            val transcriptResult = if (current.streamingSession != null) {
                                val streamed = current.streamingSession.finishAndAwaitTranscript()
                                if (streamed.isSuccess && !streamed.getOrNull().isNullOrBlank()) {
                                    streamed
                                } else {
                                    sttEngine.transcribeUtterance(current.pcmBytes, current.routing.format)
                                }
                            } else {
                                sttEngine.transcribeUtterance(current.pcmBytes, current.routing.format)
                            }
                            val elapsedMs = System.currentTimeMillis() - sttStartMs
                            transcriptResult.fold(
                                onSuccess = { text ->
                                    val isRecognized = text.isNotBlank()
                                    if (isRecognized) {
                                        BuddyTraceBus.record(
                                            category = TraceCategory.STT,
                                            title = "STT Recognized",
                                            detail = "text=\"$text\" lang=${current.routing.format.languageTag} bytes=${current.pcmBytes.size} elapsed=${elapsedMs}ms",
                                            level = TraceLevel.INFO,
                                            robotId = current.robotId
                                        )
                                        _events.tryEmit(AudioPipelineEvent.TranscriptReady(current.robotId, text,
                                            isFinal = true, speechStartedAtMs = current.startedAtMs))
                                    } else if (current.forceFinalize) {
                                        BuddyTraceBus.record(
                                            category = TraceCategory.STT,
                                            title = "STT Empty Result",
                                            detail = "lang=${current.routing.format.languageTag} bytes=${current.pcmBytes.size} elapsed=${elapsedMs}ms",
                                            level = TraceLevel.WARN,
                                            robotId = current.robotId
                                        )
                                        _events.tryEmit(
                                            AudioPipelineEvent.StreamError(
                                                current.robotId,
                                                "Didn't catch clear speech from mic (${current.routing.format.languageTag})"
                                            )
                                        )
                                    }
                                },
                                onFailure = { error ->
                                    BuddyTraceBus.record(
                                        category = TraceCategory.STT,
                                        title = "STT Failed",
                                        detail = "${error.message} (${current.pcmBytes.size}B, ${elapsedMs}ms)",
                                        level = TraceLevel.ERROR,
                                        robotId = current.robotId
                                    )
                                    _events.tryEmit(
                                        AudioPipelineEvent.StreamError(
                                            current.robotId,
                                            error.message ?: "Speech transcription failed"
                                        )
                                    )
                                }
                            )
                            nextItem = pendingUtterance.getAndSet(null)
                        }
                    } finally {
                        sttInFlight.set(false)
                        if (_activeRouting.value != null && _state.value == AudioPipelineState.TRANSCRIBING) {
                            setState(AudioPipelineState.LISTENING)
                        }
                    }
                }
            } else {
                finishedStreamingSession?.cancel()
                if (forceFinalize && routing.source == AudioSource.ROBOT_MIC_WIFI) {
                    BuddyTraceBus.record(
                        category = TraceCategory.AUDIO_MIC,
                        title = "ESP32 Mic stopped with silence",
                        detail = "No voice energy crossed threshold during stream",
                        level = TraceLevel.WARN,
                        robotId = robotId
                    )
                }
            }
        }
    }

    /**
     * Synthesizes and plays back [text] on the configured [AudioSink] (Phone speaker or Robot speaker over Wi-Fi).
     * Cancels any prior active playback and supports immediate [bargeIn] interruption.
     */
    fun speakResponse(robotId: String, text: String): Job? {
        if (text.isBlank()) return null
        return speakStreaming(robotId, flowOf(text))
    }

    /**
     * True streaming TTS pipeline: synthesizes and streams each completed sentence from [sentences]
     * to the phone or ESP32-S3 speaker immediately while the LLM continues generating subsequent sentences.
     */
    fun speakStreaming(robotId: String, sentences: Flow<String>): Job? {
        val routing = _activeRouting.value ?: return null
        if (routing.robotId != robotId) return null

        activeSpeechJob?.cancel()
        ttsEngine.stop()
        jitterBuffer.clear()

        val job = scope.launch {
            setState(AudioPipelineState.SPEAKING)
            ttsEngine.setLanguageTag(routing.format.languageTag)
            when (routing.sink) {
                AudioSink.PHONE_SPEAKER -> {
                    var isFirstChunk = true
                    sentences.collect { sentence ->
                        if (!isActive || sentence.isBlank()) return@collect
                        val result = ttsEngine.speakLocally(sentence, flush = isFirstChunk)
                        isFirstChunk = false
                        if (!isActive) return@collect
                        result.onFailure { err ->
                            _events.tryEmit(AudioPipelineEvent.StreamError(robotId, err.message ?: "Local TTS failed"))
                        }
                    }
                }

                AudioSink.ROBOT_SPEAKER_WIFI -> {
                    val synthesizedQueue = Channel<ByteArray>(capacity = 4)
                    val producer = launch {
                        try {
                            sentences.collect { sentence ->
                                if (!isActive || sentence.isBlank()) return@collect
                                val synthResult = ttsEngine.synthesizeToPcm(sentence, routing.format)
                                if (!isActive) return@collect
                                synthResult.fold(
                                    onSuccess = { pcmBytes ->
                                        if (pcmBytes.isNotEmpty()) {
                                            synthesizedQueue.send(pcmBytes)
                                        }
                                    },
                                    onFailure = { err ->
                                        _events.tryEmit(
                                            AudioPipelineEvent.StreamError(
                                                robotId,
                                                err.message ?: "Robot TTS synthesis failed"
                                            )
                                        )
                                    }
                                )
                            }
                        } finally {
                            synthesizedQueue.close()
                        }
                    }

                    var emittedAnyFrame = false
                    var sentLastFlag = false
                    var frameIdx = 0L
                    for (pcmBytes in synthesizedQueue) {
                        if (!isActive) break
                        val isFinalChunk = synthesizedQueue.isClosedForReceive
                        frameIdx = emitChunkedRobotFrames(
                            robotId = robotId,
                            pcmBytes = pcmBytes,
                            format = routing.format,
                            startFrameIdx = frameIdx,
                            markLastFrame = isFinalChunk
                        )
                        emittedAnyFrame = true
                        if (isFinalChunk) sentLastFlag = true
                    }
                    producer.join()
                    if (isActive && emittedAnyFrame && !sentLastFlag) {
                        val endFrame = BinaryAudioFrame(
                            flags = BinaryAudioFrame.FLAG_LAST_FRAME,
                            streamIdHash = robotId.hashCode(),
                            sequence = outboundSequence.incrementAndGet(),
                            timestampMs = frameIdx * routing.format.frameDurationMs,
                            audioBytes = ByteArray(0)
                        )
                        _events.emit(AudioPipelineEvent.OutboundRobotAudioFrame(robotId, endFrame))
                    }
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
        activeStreamingStt?.cancel()
        activeStreamingStt = null
        ttsEngine.stop()
        jitterBuffer.clear()
        synchronized(utteranceLock) {
            utteranceBuffer.reset()
            utteranceStartedAtMs = null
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
        format: AudioFormatConfig,
        startFrameIdx: Long = 0L,
        markLastFrame: Boolean = true
    ): Long {
        if (pcmBytes.isEmpty()) return startFrameIdx
        val frameSize = format.bytesPerFrame
        val streamIdHash = robotId.hashCode()
        val useOpus = format.codec.equals("opus", ignoreCase = true) && opusCodec.isAvailable
        var offset = 0
        var frameIdx = startFrameIdx

        while (offset < pcmBytes.size && currentCoroutineContext().isActive) {
            val end = minOf(offset + frameSize, pcmBytes.size)
            val chunk = pcmBytes.copyOfRange(offset, end)
            val isLastInChunk = end >= pcmBytes.size
            val isLast = markLastFrame && isLastInChunk
            jitterBuffer.push(chunk)
            val buffered = jitterBuffer.pop() ?: chunk

            val encodedOpus = if (useOpus) {
                opusCodec.encodeFrame(buffered, format.sampleRateHz, format.channels)
            } else {
                null
            }
            val payloadBytes = encodedOpus ?: buffered
            val flags = (if (isLast) BinaryAudioFrame.FLAG_LAST_FRAME else 0) or
                (if (encodedOpus != null) BinaryAudioFrame.FLAG_OPUS else 0)

            val frame = BinaryAudioFrame(
                flags = flags,
                streamIdHash = streamIdHash,
                sequence = outboundSequence.incrementAndGet(),
                timestampMs = frameIdx * format.frameDurationMs,
                audioBytes = payloadBytes
            )
            _events.emit(AudioPipelineEvent.OutboundRobotAudioFrame(robotId, frame))
            offset = end
            frameIdx++
            if (!isLastInChunk && currentCoroutineContext().isActive) {
                delay(format.frameDurationMs.toLong())
            }
        }
        return frameIdx
    }

    private fun setState(newState: AudioPipelineState) {
        _state.value = newState
        _events.tryEmit(AudioPipelineEvent.StateChanged(newState))
    }

    private companion object {
        private const val MAX_UTTERANCE_BYTES = 16_000 * 2 * 5
        private const val PRE_ROLL_LIMIT = 4
        private const val MIN_SPEECH_FRAMES = 8
        private const val MIN_P90_OVER_FLOOR = 1.55
        private const val MIN_CREST = 1.35
        private const val MIN_VOICE_DIFF_RATIO = 0.40
    }

    internal data class SpeechLikeness(
        val isSpeechLike: Boolean,
        val reason: String,
        val frames: Int,
        val meanRms: Double,
        val p90Rms: Double,
        val crest: Double
    )

    internal fun assessSpeechLikeness(
        frameRms: List<Double>,
        noiseFloor: Double,
        maxDiffRatio: Double = -1.0
    ): SpeechLikeness {
        val n = frameRms.size
        if (n < MIN_SPEECH_FRAMES) {
            return SpeechLikeness(false, "too_short", n, frameRms.average().takeIf { !it.isNaN() } ?: 0.0, 0.0, 0.0)
        }
        val sorted = frameRms.sorted()
        val mean = frameRms.average()
        val p10 = sorted[(n * 0.10).toInt().coerceIn(0, n - 1)]
        val p90 = sorted[(n * 0.90).toInt().coerceIn(0, n - 1)]
        val crest = if (p10 > 1.0) p90 / p10 else Double.MAX_VALUE
        val adaptiveMode = noiseFloor > 0.0
        val floor = if (adaptiveMode) noiseFloor.coerceAtLeast(150.0) else 150.0
        return when {
            adaptiveMode && p90 < floor * MIN_P90_OVER_FLOOR ->
                SpeechLikeness(false, "not_above_floor", n, mean, p90, crest)
            crest < MIN_CREST ->
                SpeechLikeness(false, "flat_envelope", n, mean, p90, crest)
            adaptiveMode && maxDiffRatio >= 0.0 && maxDiffRatio < MIN_VOICE_DIFF_RATIO ->
                SpeechLikeness(false, "low_hf_wind", n, mean, p90, crest)
            else -> SpeechLikeness(true, "speech_like", n, mean, p90, crest)
        }
    }
}
