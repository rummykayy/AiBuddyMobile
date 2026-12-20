package com.buddy.mobile.ai.audio

import com.buddy.mobile.connectivity.protocol.BinaryAudioFrame
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder

@OptIn(ExperimentalCoroutinesApi::class)
class AudioPipelineTest {

    private class FakeSttEngine(
        private val responseText: String = "hello buddy"
    ) : SpeechToTextEngine {
        override val isOfflineCapable: Boolean = true
        val transcribedChunks = mutableListOf<ByteArray>()

        override suspend fun transcribeUtterance(
            pcm16Audio: ByteArray,
            format: AudioFormatConfig
        ): Result<String> {
            transcribedChunks.add(pcm16Audio)
            return Result.success(responseText)
        }
    }

    private class FakeTtsEngine(
        private val hangOnSpeak: Boolean = false
    ) : TextToSpeechEngine {
        private val _isSpeaking = MutableStateFlow(false)
        override val isSpeaking: StateFlow<Boolean> = _isSpeaking.asStateFlow()

        var speakLocallyCount = 0
        var synthesizeCount = 0
        var stopCount = 0
        var pcmToReturn = ByteArray(1280) { 0x11 }
        private var activeGate: CompletableDeferred<Unit>? = null

        override suspend fun synthesizeToPcm(
            text: String,
            format: AudioFormatConfig
        ): Result<ByteArray> {
            synthesizeCount++
            _isSpeaking.value = true
            if (hangOnSpeak) {
                val gate = CompletableDeferred<Unit>()
                activeGate = gate
                gate.await()
            }
            _isSpeaking.value = false
            return Result.success(pcmToReturn)
        }

        override suspend fun speakLocally(text: String): Result<Unit> {
            speakLocallyCount++
            _isSpeaking.value = true
            if (hangOnSpeak) {
                val gate = CompletableDeferred<Unit>()
                activeGate = gate
                gate.await()
            }
            _isSpeaking.value = false
            return Result.success(Unit)
        }

        override fun stop() {
            stopCount++
            _isSpeaking.value = false
            activeGate?.let { gate ->
                if (!gate.isCompleted) {
                    gate.complete(Unit)
                }
            }
        }

        override fun shutdown() {
            stop()
        }
    }

    private fun pcmFrameWithAmplitude(amplitude: Short, samples: Int = 320): ByteArray {
        val buf = ByteBuffer.allocate(samples * 2).order(ByteOrder.LITTLE_ENDIAN)
        repeat(samples) { buf.putShort(amplitude) }
        return buf.array()
    }

    @Test
    fun energyVad_detectsSpeechStartActiveAndEndWithHangover() {
        val vad = EnergyFrameVadDetector(
            speechRmsThreshold = 400.0,
            startTriggerFrames = 2,
            hangoverSilenceFrames = 2
        )
        val silence = pcmFrameWithAmplitude(10)
        val speech = pcmFrameWithAmplitude(2000)

        assertEquals(VadEventType.SILENCE, vad.processPcm16Frame(silence).type)
        assertEquals(VadEventType.SILENCE, vad.processPcm16Frame(speech).type)
        assertEquals(VadEventType.SPEECH_START, vad.processPcm16Frame(speech).type)
        assertEquals(VadEventType.SPEECH_ACTIVE, vad.processPcm16Frame(speech).type)
        assertEquals(VadEventType.SPEECH_ACTIVE, vad.processPcm16Frame(silence).type)
        assertEquals(VadEventType.SPEECH_END, vad.processPcm16Frame(silence).type)
        assertEquals(VadEventType.SILENCE, vad.processPcm16Frame(silence).type)
    }

    @Test
    fun pipeline_enforcesExplicitAudioSource_robotMicVsPhoneMic() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val vad = EnergyFrameVadDetector(speechRmsThreshold = 400.0, startTriggerFrames = 1, hangoverSilenceFrames = 1)
        val stt = FakeSttEngine("from robot mic")
        val tts = FakeTtsEngine()
        val pipeline = AudioPipeline(vad, stt, tts, BoundedAudioJitterBuffer(), dispatcher)

        val events = mutableListOf<AudioPipelineEvent>()
        val collectJob = launch { pipeline.events.collect { events.add(it) } }
        advanceUntilIdle()

        pipeline.configureRouting(
            AudioRoutingConfig(
                robotId = "robot-1",
                source = AudioSource.ROBOT_MIC_WIFI,
                sink = AudioSink.ROBOT_SPEAKER_WIFI
            )
        )

        // Phone mic audio must be ignored when ROBOT_MIC_WIFI is selected
        pipeline.ingestPhoneAudioFrame("robot-1", pcmFrameWithAmplitude(3000), isLastFrame = true)
        assertTrue(stt.transcribedChunks.isEmpty())

        // Robot mic audio over Wi-Fi must be accepted and transcribed
        val robotFrame = BinaryAudioFrame(
            flags = BinaryAudioFrame.FLAG_LAST_FRAME,
            streamIdHash = "robot-1".hashCode(),
            sequence = 1L,
            timestampMs = 20L,
            audioBytes = pcmFrameWithAmplitude(3000)
        )
        pipeline.ingestRobotAudioFrame("robot-1", robotFrame)
        advanceUntilIdle()

        assertEquals(1, stt.transcribedChunks.size)
        val transcriptEvents = events.filterIsInstance<AudioPipelineEvent.TranscriptReady>()
        assertEquals(1, transcriptEvents.size)
        assertEquals("from robot mic", transcriptEvents.first().text)

        collectJob.cancel()
    }

    @Test
    fun pipeline_routesPlaybackToRobotSpeakerOrPhoneSpeaker() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val vad = EnergyFrameVadDetector()
        val stt = FakeSttEngine()
        val tts = FakeTtsEngine().apply {
            pcmToReturn = ByteArray(1000) { 0x22 } // 640 + 360 -> 2 frames
        }
        val pipeline = AudioPipeline(vad, stt, tts, BoundedAudioJitterBuffer(), dispatcher)

        val events = mutableListOf<AudioPipelineEvent>()
        val collectJob = launch { pipeline.events.collect { events.add(it) } }
        advanceUntilIdle()

        pipeline.configureRouting(
            AudioRoutingConfig("robot-1", AudioSource.ROBOT_MIC_WIFI, AudioSink.ROBOT_SPEAKER_WIFI)
        )
        pipeline.speakResponse("robot-1", "Hello there")
        advanceUntilIdle()

        assertEquals(1, tts.synthesizeCount)
        assertEquals(0, tts.speakLocallyCount)
        val outbound = events.filterIsInstance<AudioPipelineEvent.OutboundRobotAudioFrame>()
        assertEquals(2, outbound.size)
        assertFalse(outbound[0].frame.isLastFrame)
        assertTrue(outbound[1].frame.isLastFrame)

        pipeline.configureRouting(
            AudioRoutingConfig("robot-1", AudioSource.PHONE_MIC, AudioSink.PHONE_SPEAKER)
        )
        pipeline.speakResponse("robot-1", "Local reply")
        advanceUntilIdle()
        assertEquals(1, tts.speakLocallyCount)

        collectJob.cancel()
    }

    @Test
    fun pipeline_bargeInCancelsTtsClearsJitterBufferAndEmitsEvent() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val vad = EnergyFrameVadDetector(speechRmsThreshold = 400.0, startTriggerFrames = 1, hangoverSilenceFrames = 1)
        val stt = FakeSttEngine()
        val tts = FakeTtsEngine(hangOnSpeak = true)
        val jitter = BoundedAudioJitterBuffer()
        val pipeline = AudioPipeline(vad, stt, tts, jitter, dispatcher)

        val events = mutableListOf<AudioPipelineEvent>()
        val collectJob = launch { pipeline.events.collect { events.add(it) } }
        advanceUntilIdle()

        pipeline.configureRouting(
            AudioRoutingConfig("robot-1", AudioSource.ROBOT_MIC_WIFI, AudioSink.PHONE_SPEAKER)
        )
        val speechJob = pipeline.speakResponse("robot-1", "A long story")
        advanceUntilIdle()
        jitter.push(ByteArray(640))
        assertEquals(AudioPipelineState.SPEAKING, pipeline.state.value)
        assertEquals(1, pipeline.pendingJitterFramesCount())

        // Incoming speech while SPEAKING triggers automatic VAD barge-in
        val interruptFrame = BinaryAudioFrame(
            streamIdHash = "robot-1".hashCode(),
            sequence = 2L,
            timestampMs = 40L,
            audioBytes = pcmFrameWithAmplitude(3500)
        )
        pipeline.ingestRobotAudioFrame("robot-1", interruptFrame)
        advanceUntilIdle()

        assertTrue(speechJob?.isCancelled == true || speechJob?.isCompleted == true)
        assertTrue(tts.stopCount >= 1)
        assertEquals(0, pipeline.pendingJitterFramesCount())
        val bargeInEvents = events.filterIsInstance<AudioPipelineEvent.BargeInTriggered>()
        assertEquals(1, bargeInEvents.size)
        assertEquals("robot-1", bargeInEvents.first().robotId)

        collectJob.cancel()
    }

    private fun robotFrame(amplitude: Short, seq: Long) = BinaryAudioFrame(
        streamIdHash = "robot-1".hashCode(),
        sequence = seq,
        timestampMs = seq * 20L,
        audioBytes = pcmFrameWithAmplitude(amplitude)
    )

    @Test
    fun steadyAmbientNoise_isNeverSentToStt_andRaisesVadNoiseFloor() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val vad = EnergyFrameVadDetector(
            speechRmsThreshold = 400.0,
            startTriggerFrames = 1,
            hangoverSilenceFrames = 2,
            adaptiveNoiseFloor = true
        )
        val stt = FakeSttEngine("should not be called")
        val pipeline = AudioPipeline(vad, stt, FakeTtsEngine(), BoundedAudioJitterBuffer(), dispatcher)
        pipeline.configureRouting(
            AudioRoutingConfig("robot-1", AudioSource.ROBOT_MIC_WIFI, AudioSink.ROBOT_SPEAKER_WIFI)
        )

        var seq = 0L
        // Seed noise floor with quiet frames, then 40 frames of steady loud-ish room noise (flat envelope).
        repeat(8) { pipeline.ingestRobotAudioFrame("robot-1", robotFrame(100, seq++)) }
        repeat(40) { pipeline.ingestRobotAudioFrame("robot-1", robotFrame(1500, seq++)) }
        repeat(4) { pipeline.ingestRobotAudioFrame("robot-1", robotFrame(10, seq++)) }
        advanceUntilIdle()

        assertTrue("steady noise must not reach STT", stt.transcribedChunks.isEmpty())
        assertTrue("VAD noise floor must adapt upward", vad.noiseFloorEstimate >= 1000.0)
    }

    @Test
    fun speechWithPausesAndPeaks_isSentToStt() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val vad = EnergyFrameVadDetector(
            speechRmsThreshold = 400.0,
            startTriggerFrames = 1,
            hangoverSilenceFrames = 2,
            adaptiveNoiseFloor = false
        )
        val stt = FakeSttEngine("what is today's date")
        val pipeline = AudioPipeline(vad, stt, FakeTtsEngine(), BoundedAudioJitterBuffer(), dispatcher)
        val events = mutableListOf<AudioPipelineEvent>()
        val collectJob = launch { pipeline.events.collect { events.add(it) } }
        advanceUntilIdle()
        pipeline.configureRouting(
            AudioRoutingConfig("robot-1", AudioSource.ROBOT_MIC_WIFI, AudioSink.ROBOT_SPEAKER_WIFI)
        )

        var seq = 0L
        repeat(12) { pipeline.ingestRobotAudioFrame("robot-1", robotFrame(3000, seq++)) }
        repeat(12) { pipeline.ingestRobotAudioFrame("robot-1", robotFrame(800, seq++)) }
        repeat(8) { pipeline.ingestRobotAudioFrame("robot-1", robotFrame(3000, seq++)) }
        repeat(4) { pipeline.ingestRobotAudioFrame("robot-1", robotFrame(10, seq++)) }
        advanceUntilIdle()

        assertEquals(1, stt.transcribedChunks.size)
        assertEquals(
            "what is today's date",
            events.filterIsInstance<AudioPipelineEvent.TranscriptReady>().single().text
        )
        collectJob.cancel()
    }

    private fun sineRobotFrame(freqHz: Double, amplitude: Int, seq: Long, samples: Int = 320): BinaryAudioFrame {
        val buf = ByteBuffer.allocate(samples * 2).order(ByteOrder.LITTLE_ENDIAN)
        for (i in 0 until samples) {
            val t = (seq * samples + i) / 16_000.0
            val v = (kotlin.math.sin(2.0 * Math.PI * freqHz * t) * amplitude).toInt().coerceIn(-32768, 32767)
            buf.putShort(v.toShort())
        }
        return BinaryAudioFrame(
            streamIdHash = "robot-1".hashCode(),
            sequence = seq,
            timestampMs = seq * 20L,
            audioBytes = buf.array()
        )
    }

    @Test
    fun lowFrequencyFanWind_isRejectedWhileVoiceFormantsPassInAdaptiveMode() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val vad = EnergyFrameVadDetector(
            speechRmsThreshold = 400.0,
            startTriggerFrames = 2,
            hangoverSilenceFrames = 2,
            adaptiveNoiseFloor = true
        )
        val stt = FakeSttEngine("Buddy what time is it")
        val pipeline = AudioPipeline(vad, stt, FakeTtsEngine(), BoundedAudioJitterBuffer(), dispatcher)
        pipeline.configureRouting(
            AudioRoutingConfig("robot-1", AudioSource.ROBOT_MIC_WIFI, AudioSink.ROBOT_SPEAKER_WIFI)
        )

        var seq = 0L
        repeat(8) { pipeline.ingestRobotAudioFrame("robot-1", robotFrame(120, seq++)) }
        // Gusting 120 Hz fan wind (high crest, <400 Hz -> low diff ratio) must be rejected
        repeat(12) { pipeline.ingestRobotAudioFrame("robot-1", sineRobotFrame(120.0, 2800, seq++)) }
        repeat(8) { pipeline.ingestRobotAudioFrame("robot-1", sineRobotFrame(120.0, 900, seq++)) }
        repeat(10) { pipeline.ingestRobotAudioFrame("robot-1", sineRobotFrame(120.0, 3200, seq++)) }
        repeat(4) { pipeline.ingestRobotAudioFrame("robot-1", robotFrame(100, seq++)) }
        advanceUntilIdle()
        assertTrue("120 Hz fan wind must not trigger STT", stt.transcribedChunks.isEmpty())

        // Speech-band audio (1400 Hz formants with syllable modulation) must pass immediately
        repeat(12) { pipeline.ingestRobotAudioFrame("robot-1", sineRobotFrame(1400.0, 3200, seq++)) }
        repeat(6) { pipeline.ingestRobotAudioFrame("robot-1", sineRobotFrame(1400.0, 900, seq++)) }
        repeat(12) { pipeline.ingestRobotAudioFrame("robot-1", sineRobotFrame(1800.0, 3600, seq++)) }
        repeat(4) { pipeline.ingestRobotAudioFrame("robot-1", robotFrame(100, seq++)) }
        advanceUntilIdle()
        assertEquals(1, stt.transcribedChunks.size)
    }

    @Test
    fun secondUtteranceWhileSttBusy_isQueuedInsteadOfDropped() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val vad = EnergyFrameVadDetector(speechRmsThreshold = 400.0, startTriggerFrames = 1, hangoverSilenceFrames = 2)
        val gate = CompletableDeferred<Unit>()
        val seenSizes = mutableListOf<Int>()
        val blockingStt = object : SpeechToTextEngine {
            override val isOfflineCapable: Boolean = true
            override suspend fun transcribeUtterance(pcm16Audio: ByteArray, format: AudioFormatConfig): Result<String> {
                seenSizes.add(pcm16Audio.size)
                if (seenSizes.size == 1) {
                    gate.await()
                    return Result.success("")
                }
                return Result.success("Buddy hello")
            }
        }
        val pipeline = AudioPipeline(vad, blockingStt, FakeTtsEngine(), BoundedAudioJitterBuffer(), dispatcher)
        val events = mutableListOf<AudioPipelineEvent>()
        val collectJob = launch { pipeline.events.collect { events.add(it) } }
        advanceUntilIdle()
        pipeline.configureRouting(
            AudioRoutingConfig("robot-1", AudioSource.ROBOT_MIC_WIFI, AudioSink.ROBOT_SPEAKER_WIFI)
        )

        var seq = 0L
        // First clip enters STT and blocks on gate
        repeat(12) { pipeline.ingestRobotAudioFrame("robot-1", robotFrame(2500, seq++)) }
        repeat(8) { pipeline.ingestRobotAudioFrame("robot-1", robotFrame(700, seq++)) }
        repeat(10) { pipeline.ingestRobotAudioFrame("robot-1", robotFrame(2500, seq++)) }
        repeat(3) { pipeline.ingestRobotAudioFrame("robot-1", robotFrame(20, seq++)) }
        advanceUntilIdle()
        assertEquals(1, seenSizes.size)

        // User speaks while first STT is still in-flight -> queued, NOT dropped
        repeat(12) { pipeline.ingestRobotAudioFrame("robot-1", robotFrame(3200, seq++)) }
        repeat(8) { pipeline.ingestRobotAudioFrame("robot-1", robotFrame(800, seq++)) }
        repeat(12) { pipeline.ingestRobotAudioFrame("robot-1", robotFrame(3200, seq++)) }
        repeat(3) { pipeline.ingestRobotAudioFrame("robot-1", robotFrame(20, seq++)) }
        advanceUntilIdle()

        gate.complete(Unit)
        advanceUntilIdle()

        assertEquals(2, seenSizes.size)
        assertEquals(
            "Buddy hello",
            events.filterIsInstance<AudioPipelineEvent.TranscriptReady>().single().text
        )
        collectJob.cancel()
    }

    @Test
    fun vadReportNoSpeech_raisesAdaptiveFloorOnlyWhenAdaptive() {
        val adaptive = EnergyFrameVadDetector(adaptiveNoiseFloor = true)
        adaptive.reportNoSpeech(1500.0)
        assertTrue(adaptive.noiseFloorEstimate >= 1500.0)

        val fixed = EnergyFrameVadDetector(speechRmsThreshold = 400.0, adaptiveNoiseFloor = false)
        val before = fixed.noiseFloorEstimate
        fixed.reportNoSpeech(2500.0)
        assertEquals(before, fixed.noiseFloorEstimate, 0.0001)
    }

    private fun buildPcm16Wav(
        sampleRateHz: Int,
        channels: Int,
        interleavedSamples: ShortArray
    ): ByteArray {
        val dataBytes = interleavedSamples.size * 2
        val byteRate = sampleRateHz * channels * 2
        val blockAlign = channels * 2
        val buf = ByteBuffer.allocate(44 + dataBytes).order(ByteOrder.LITTLE_ENDIAN)
        buf.put("RIFF".toByteArray(Charsets.US_ASCII))
        buf.putInt(36 + dataBytes)
        buf.put("WAVE".toByteArray(Charsets.US_ASCII))
        buf.put("fmt ".toByteArray(Charsets.US_ASCII))
        buf.putInt(16) // PCM fmt chunk size
        buf.putShort(1) // AudioFormat = 1 (PCM)
        buf.putShort(channels.toShort())
        buf.putInt(sampleRateHz)
        buf.putInt(byteRate)
        buf.putShort(blockAlign.toShort())
        buf.putShort(16) // bitsPerSample
        buf.put("data".toByteArray(Charsets.US_ASCII))
        buf.putInt(dataBytes)
        for (sample in interleavedSamples) {
            buf.putShort(sample)
        }
        return buf.array()
    }

    @Test
    fun ttsConvertWavToPcm16_resamples24kHzAnd22050HzTo16kHzMonoPcm16() {
        // 1. 24 kHz mono (100 ms = 2400 frames) -> 16 kHz mono (1600 frames = 3200 bytes)
        val samples24k = ShortArray(2400) { idx ->
            (kotlin.math.sin(2.0 * Math.PI * 440.0 * idx / 24_000.0) * 12_000.0).toInt().toShort()
        }
        val wav24k = buildPcm16Wav(sampleRateHz = 24_000, channels = 1, interleavedSamples = samples24k)
        val pcmFrom24k = AndroidTextToSpeechEngine.convertWavToPcm16(
            wavBytes = wav24k,
            targetSampleRateHz = 16_000,
            targetChannels = 1
        )
        assertEquals(1600 * 2, pcmFrom24k.size)
        val outBuf24k = ByteBuffer.wrap(pcmFrom24k).order(ByteOrder.LITTLE_ENDIAN)
        val resampled24k = ShortArray(1600) { outBuf24k.short }
        assertEquals(samples24k[0], resampled24k[0])
        assertEquals(samples24k[240], resampled24k[160])

        // 2. 22.05 kHz stereo (100 ms = 2205 frames) -> 16 kHz mono (1600 frames = 3200 bytes)
        val samples22kStereo = ShortArray(2205 * 2) { i ->
            if (i % 2 == 0) 4000.toShort() else 2000.toShort()
        }
        val wav22k = buildPcm16Wav(sampleRateHz = 22_050, channels = 2, interleavedSamples = samples22kStereo)
        val pcmFrom22k = AndroidTextToSpeechEngine.convertWavToPcm16(
            wavBytes = wav22k,
            targetSampleRateHz = 16_000,
            targetChannels = 1
        )
        assertEquals(1600 * 2, pcmFrom22k.size)
        val outBuf22k = ByteBuffer.wrap(pcmFrom22k).order(ByteOrder.LITTLE_ENDIAN)
        repeat(1600) {
            assertEquals(3000.toShort(), outBuf22k.short)
        }
    }

    @Test
    fun speakStreaming_synthesizesSentencesIncrementallyAndMarksLastFrame() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val vad = EnergyFrameVadDetector()
        val stt = FakeSttEngine()
        val tts = FakeTtsEngine().apply { pcmToReturn = ByteArray(640) { 0x1A } }
        val pipeline = AudioPipeline(vad, stt, tts, BoundedAudioJitterBuffer(), dispatcher)

        val events = mutableListOf<AudioPipelineEvent>()
        val collectJob = launch { pipeline.events.collect { events.add(it) } }
        advanceUntilIdle()

        pipeline.configureRouting(
            AudioRoutingConfig("robot-1", AudioSource.ROBOT_MIC_WIFI, AudioSink.ROBOT_SPEAKER_WIFI)
        )
        pipeline.speakStreaming(
            "robot-1",
            kotlinx.coroutines.flow.flowOf("First sentence.", "Second sentence!")
        )
        advanceUntilIdle()

        assertEquals(2, tts.synthesizeCount)
        val outbound = events.filterIsInstance<AudioPipelineEvent.OutboundRobotAudioFrame>()
        assertTrue("Expected at least 2 audio frames", outbound.size >= 2)
        assertTrue("Final emitted frame must carry FLAG_LAST_FRAME", outbound.last().frame.isLastFrame)
        assertFalse("Earlier frames must not carry FLAG_LAST_FRAME", outbound.first().frame.isLastFrame)
        collectJob.cancel()
    }

    @Test
    fun opusCodecFrame_decodesAndEncodesWhenCodecAvailable() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val vad = EnergyFrameVadDetector(speechRmsThreshold = 400.0, startTriggerFrames = 1, hangoverSilenceFrames = 1)
        val stt = FakeSttEngine("opus transcript")
        val tts = FakeTtsEngine().apply { pcmToReturn = ByteArray(640) { 0x2A } }
        val fakeOpusCodec = object : BuddyAudioCodec {
            override val codecName: String = "opus"
            override val frameFlag: Int = BinaryAudioFrame.FLAG_OPUS
            override val isAvailable: Boolean = true
            override fun encodeFrame(pcm16Bytes: ByteArray, sampleRateHz: Int, channels: Int): ByteArray =
                byteArrayOf(0x7F, 0x01) + pcm16Bytes.take(16).toByteArray()
            override fun decodeFrame(encodedBytes: ByteArray, sampleRateHz: Int, channels: Int): ByteArray =
                pcmFrameWithAmplitude(3200)
        }
        val pipeline = AudioPipeline(vad, stt, tts, BoundedAudioJitterBuffer(), dispatcher, fakeOpusCodec)
        val events = mutableListOf<AudioPipelineEvent>()
        val collectJob = launch { pipeline.events.collect { events.add(it) } }
        advanceUntilIdle()

        pipeline.configureRouting(
            AudioRoutingConfig(
                robotId = "robot-1",
                source = AudioSource.ROBOT_MIC_WIFI,
                sink = AudioSink.ROBOT_SPEAKER_WIFI,
                format = AudioFormatConfig(codec = "opus")
            )
        )

        val opusInbound = BinaryAudioFrame(
            flags = BinaryAudioFrame.FLAG_LAST_FRAME or BinaryAudioFrame.FLAG_OPUS,
            streamIdHash = "robot-1".hashCode(),
            sequence = 1L,
            timestampMs = 20L,
            audioBytes = byteArrayOf(0x01, 0x02, 0x03)
        )
        pipeline.ingestRobotAudioFrame("robot-1", opusInbound)
        advanceUntilIdle()
        assertEquals(1, stt.transcribedChunks.size)

        pipeline.speakResponse("robot-1", "Opus reply.")
        advanceUntilIdle()
        val outbound = events.filterIsInstance<AudioPipelineEvent.OutboundRobotAudioFrame>()
        assertTrue(outbound.isNotEmpty())
        assertTrue(outbound.first().frame.isOpus)
        collectJob.cancel()
    }
}
