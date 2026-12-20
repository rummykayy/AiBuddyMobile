package com.buddy.mobile.ai.audio

import android.content.Context
import android.content.Intent
import android.media.AudioFormat
import android.os.Build
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.util.Log
import com.buddy.mobile.core.common.BuddyTraceBus
import com.buddy.mobile.core.common.TraceCategory
import com.buddy.mobile.core.common.TraceLevel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Locale
import java.util.concurrent.atomic.AtomicReference
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.coroutines.resume

/**
 * Real-time streaming STT session allowing live PCM16 frames to be fed as they arrive
 * from the robot/phone mic without buffering the whole utterance or replaying at 1x speed.
 */
interface StreamingSpeechSession {
    fun feedPcm16(pcm16Bytes: ByteArray)
    suspend fun finishAndAwaitTranscript(): Result<String>
    fun cancel()
}

/**
 * Pluggable offline PCM16 STT backend hook (e.g., whisper.cpp JNI or Sherpa-ONNX)
 * usable across all Android API levels (`minSdk = 29+`) for robot & phone PCM streams.
 */
interface LocalPcmSttBackend {
    val backendName: String
    fun isModelAvailable(context: Context): Boolean
    suspend fun transcribePcm16(
        context: Context,
        pcm16Audio: ByteArray,
        format: AudioFormatConfig
    ): Result<String>
}

object LocalSttBackendRegistry {
    @Volatile
    var activeBackend: LocalPcmSttBackend? = null

    fun discoverModelDir(context: Context): File? {
        val candidates = listOfNotNull(
            File(context.filesDir, "stt"),
            context.getExternalFilesDir("stt")
        )
        return candidates.firstOrNull { dir ->
            dir.exists() && dir.listFiles()?.any { file ->
                (file.name.startsWith("ggml-", ignoreCase = true) && file.extension.equals("bin", ignoreCase = true)) ||
                    file.extension.equals("onnx", ignoreCase = true) ||
                    (file.isDirectory && file.name.contains("sherpa", ignoreCase = true))
            } == true
        }
    }
}

/**
 * On-device Speech-To-Text interface (e.g., whisper.cpp / Sherpa-ONNX / Moonshine / Android SpeechRecognizer).
 */
interface SpeechToTextEngine {
    val isOfflineCapable: Boolean
    val supportsStreaming: Boolean get() = false
    suspend fun transcribeUtterance(pcm16Audio: ByteArray, format: AudioFormatConfig): Result<String>
    fun beginStreamingSession(format: AudioFormatConfig): StreamingSpeechSession? = null
}

/**
 * On-device Text-To-Speech interface supporting both local playback and PCM synthesis for robot speaker streaming.
 */
interface TextToSpeechEngine {
    val isSpeaking: StateFlow<Boolean>
    fun setLanguageTag(languageTag: String) {}
    suspend fun synthesizeToPcm(text: String, format: AudioFormatConfig): Result<ByteArray>
    suspend fun speakLocally(text: String): Result<Unit>
    suspend fun speakLocally(text: String, flush: Boolean): Result<Unit> = speakLocally(text)
    fun stop()
    fun shutdown()
}

/**
 * Bounded jitter buffer with instant clear() for barge-in cancellation.
 */
interface AudioJitterBuffer {
    fun push(frame: ByteArray)
    fun pop(): ByteArray?
    fun clear()
    fun size(): Int
}

class BoundedAudioJitterBuffer(
    private val maxFrames: Int = 64
) : AudioJitterBuffer {
    init {
        require(maxFrames > 0) { "maxFrames must be positive" }
    }

    private val lock = Any()
    private val queue = ArrayDeque<ByteArray>(maxFrames)

    override fun push(frame: ByteArray) {
        synchronized(lock) {
            if (queue.size >= maxFrames) {
                queue.removeFirst()
            }
            queue.addLast(frame.copyOf())
        }
    }

    override fun pop(): ByteArray? = synchronized(lock) {
        if (queue.isEmpty()) null else queue.removeFirst()
    }

    override fun clear() {
        synchronized(lock) {
            queue.clear()
        }
    }

    override fun size(): Int = synchronized(lock) { queue.size }
}

/**
 * Offline local STT adapter delegating to [LocalSttBackendRegistry.activeBackend] (whisper.cpp / Sherpa-ONNX)
 * when configured, or reporting discovered model folder status.
 */
@Singleton
class UnconfiguredLocalSpeechToTextEngine : SpeechToTextEngine {
    private val context: Context?

    @Inject
    constructor(@ApplicationContext context: Context) {
        this.context = context
    }

    constructor() {
        this.context = null
    }

    override val isOfflineCapable: Boolean = true

    override suspend fun transcribeUtterance(
        pcm16Audio: ByteArray,
        format: AudioFormatConfig
    ): Result<String> {
        if (pcm16Audio.isEmpty()) {
            return Result.failure(IllegalArgumentException("Audio utterance is empty"))
        }
        val ctx = context
        val backend = LocalSttBackendRegistry.activeBackend
        if (ctx != null && backend != null && backend.isModelAvailable(ctx)) {
            return backend.transcribePcm16(ctx, pcm16Audio, format)
        }
        val modelHint = ctx?.let { LocalSttBackendRegistry.discoverModelDir(it)?.absolutePath }
        return Result.failure(
            IllegalStateException(
                if (modelHint != null) {
                    "STT weights found at $modelHint, but no whisper.cpp/Sherpa-ONNX LocalPcmSttBackend is registered"
                } else {
                    "On-device STT engine model not loaded; place whisper/Sherpa-ONNX weights in files/stt or use platform STT"
                }
            )
        )
    }
}

/**
 * Android platform [SpeechToTextEngine] supporting:
 * - Zero-replay live streaming via [ParcelFileDescriptor] + `EXTRA_AUDIO_SOURCE` on Android 13+ (API 33+)
 * - Pluggable offline [LocalPcmSttBackend] (whisper.cpp / Sherpa-ONNX) on all APIs >= 29
 * - Android 10-12 (API 29-32) platform [SpeechRecognizer] fallback when local STT weights are absent
 */
@Singleton
class AndroidSpeechToTextEngine @Inject constructor(
    @ApplicationContext private val context: Context
) : SpeechToTextEngine {

    private val ioScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val unsupportedOnDeviceTags = java.util.Collections.synchronizedSet(mutableSetOf<String>())

    override val isOfflineCapable: Boolean
        get() {
            val localBackend = LocalSttBackendRegistry.activeBackend
            if (localBackend != null && localBackend.isModelAvailable(context)) return true
            return Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                SpeechRecognizer.isOnDeviceRecognitionAvailable(context)
        }

    override val supportsStreaming: Boolean
        get() = Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            (SpeechRecognizer.isRecognitionAvailable(context) ||
                SpeechRecognizer.isOnDeviceRecognitionAvailable(context))

    override fun beginStreamingSession(format: AudioFormatConfig): StreamingSpeechSession? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return null
        val hasStandard = SpeechRecognizer.isRecognitionAvailable(context)
        val hasOnDevice = SpeechRecognizer.isOnDeviceRecognitionAvailable(context) &&
            !unsupportedOnDeviceTags.contains(format.languageTag)
        if (!hasStandard && !hasOnDevice) return null
        return PipeStreamingSpeechSession(useOnDevice = !hasStandard, format = format)
    }

    override suspend fun transcribeUtterance(
        pcm16Audio: ByteArray,
        format: AudioFormatConfig
    ): Result<String> {
        if (pcm16Audio.isEmpty()) {
            return Result.failure(IllegalArgumentException("Audio utterance is empty"))
        }

        // 1) Prefer registered local whisper.cpp / Sherpa-ONNX backend on any API level (29+) when installed
        val localBackend = LocalSttBackendRegistry.activeBackend
        if (localBackend != null && localBackend.isModelAvailable(context)) {
            return localBackend.transcribePcm16(context, pcm16Audio, format)
        }

        // 2) Android 10-12 (API 29-32) fallback when EXTRA_AUDIO_SOURCE is unavailable
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
            return transcribeApi29To32Fallback(format)
        }

        val hasStandard = SpeechRecognizer.isRecognitionAvailable(context)
        val hasOnDevice = SpeechRecognizer.isOnDeviceRecognitionAvailable(context) &&
            !unsupportedOnDeviceTags.contains(format.languageTag)
        if (!hasOnDevice && !hasStandard) {
            return Result.failure(IllegalStateException("No speech recognition service available on device"))
        }

        // Prefer platform recognizer first (supports both en-US & ta-IN reliably; avoids onDevice code=13)
        if (hasStandard) {
            val stdResult = transcribeViaPipe(useOnDevice = false, pcm16Audio = pcm16Audio, format = format)
            val recognized = stdResult.getOrNull().orEmpty()
            if (recognized.isNotBlank() || !hasOnDevice) {
                return stdResult
            }
            val onDeviceResult = transcribeViaPipe(useOnDevice = true, pcm16Audio = pcm16Audio, format = format)
            return if (onDeviceResult.isSuccess) onDeviceResult else stdResult
        }
        return transcribeViaPipe(useOnDevice = true, pcm16Audio = pcm16Audio, format = format)
    }

    private suspend fun transcribeApi29To32Fallback(format: AudioFormatConfig): Result<String> {
        val discoveredSttDir = LocalSttBackendRegistry.discoverModelDir(context)
        if (!SpeechRecognizer.isRecognitionAvailable(context)) {
            return Result.failure(
                IllegalStateException(
                    "Android 10-12 fallback unavailable: no SpeechRecognizer service and no local STT backend " +
                        "(place whisper/Sherpa-ONNX weights in ${discoveredSttDir?.absolutePath ?: "files/stt"})"
                )
            )
        }
        val hasMicPerm = context.checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) ==
            android.content.pm.PackageManager.PERMISSION_GRANTED
        if (!hasMicPerm) {
            return Result.failure(
                IllegalStateException(
                    "Android 10-12 robot PCM STT requires local STT weights in files/stt or RECORD_AUDIO permission for platform fallback"
                )
            )
        }

        val recognizerRef = AtomicReference<SpeechRecognizer?>(null)
        return try {
            withTimeoutOrNull(12_000L) {
                withContext(Dispatchers.Main.immediate) {
                    val created = SpeechRecognizer.createSpeechRecognizer(context)
                    recognizerRef.set(created)
                    suspendCancellableCoroutine<Result<String>> { cont ->
                        var lastPartial = ""
                        created.setRecognitionListener(object : RecognitionListener {
                            override fun onReadyForSpeech(params: Bundle?) = Unit
                            override fun onBeginningOfSpeech() = Unit
                            override fun onRmsChanged(rmsdB: Float) = Unit
                            override fun onBufferReceived(buffer: ByteArray?) = Unit
                            override fun onEndOfSpeech() = Unit
                            override fun onEvent(eventType: Int, params: Bundle?) = Unit
                            override fun onPartialResults(partialResults: Bundle?) {
                                val p = partialResults?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()?.trim().orEmpty()
                                if (p.isNotBlank()) lastPartial = p
                            }
                            override fun onResults(results: Bundle?) {
                                val text = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()?.trim().orEmpty().ifBlank { lastPartial }
                                if (cont.isActive) cont.resume(Result.success(text))
                            }
                            override fun onError(error: Int) {
                                if (!cont.isActive) return
                                if (lastPartial.isNotBlank()) {
                                    cont.resume(Result.success(lastPartial))
                                } else if (error == SpeechRecognizer.ERROR_NO_MATCH || error == SpeechRecognizer.ERROR_SPEECH_TIMEOUT) {
                                    cont.resume(Result.success(""))
                                } else {
                                    cont.resume(Result.failure(IllegalStateException("Android 10-12 SpeechRecognizer fallback error=$error")))
                                }
                            }
                        })
                        cont.invokeOnCancellation { runCatching { created.cancel() } }
                        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                            val langTag = format.languageTag.ifBlank { Locale.getDefault().toLanguageTag() }
                            putExtra(RecognizerIntent.EXTRA_LANGUAGE, langTag)
                            putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE, langTag)
                            putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
                            putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
                        }
                        created.startListening(intent)
                    }
                }
            } ?: Result.failure(IllegalStateException("Android 10-12 SpeechRecognizer fallback timed out"))
        } finally {
            withContext(NonCancellable + Dispatchers.Main.immediate) {
                runCatching { recognizerRef.getAndSet(null)?.destroy() }
            }
        }
    }

    private inner class PipeStreamingSpeechSession(
        private val useOnDevice: Boolean,
        private val format: AudioFormatConfig
    ) : StreamingSpeechSession {
        private val pipe = runCatching { ParcelFileDescriptor.createPipe() }.getOrNull()
        private val readPfd = pipe?.get(0)
        private val writePfd = pipe?.get(1)
        private val outStream = writePfd?.let { ParcelFileDescriptor.AutoCloseOutputStream(it) }
        private val audioQueue = kotlinx.coroutines.channels.Channel<ByteArray>(capacity = kotlinx.coroutines.channels.Channel.UNLIMITED)
        private val recognitionFinished = CompletableDeferred<Result<String>>()
        private val readySignal = CompletableDeferred<Unit>()
        private val recognizerRef = AtomicReference<SpeechRecognizer?>(null)
        private val capturedPartial = AtomicReference("")
        private val closed = java.util.concurrent.atomic.AtomicBoolean(false)

        private val writerJob = ioScope.launch {
            if (outStream == null) {
                recognitionFinished.complete(Result.failure(IllegalStateException("Failed to create audio pipe")))
                return@launch
            }
            runCatching {
                withTimeoutOrNull(600L) { readySignal.await() }
                outStream.use { out ->
                    for (chunk in audioQueue) {
                        if (recognitionFinished.isCompleted) break
                        if (chunk.isNotEmpty()) {
                            out.write(chunk)
                            out.flush()
                        }
                    }
                    // Tiny 80 ms silence tail + immediate EOF so SODA/Google finalizes without 900 ms padding
                    if (!recognitionFinished.isCompleted) {
                        val tailBytes = (format.sampleRateHz * format.channels * 2 * 80) / 1000
                        out.write(ByteArray(tailBytes))
                        out.flush()
                    }
                }
            }.onFailure {
                runCatching { writePfd?.close() }
            }
        }

        private val recognizerJob = ioScope.launch {
            if (readPfd == null) return@launch
            withContext(Dispatchers.Main.immediate) {
                val created = if (useOnDevice && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    SpeechRecognizer.createOnDeviceSpeechRecognizer(context)
                } else {
                    SpeechRecognizer.createSpeechRecognizer(context)
                }
                recognizerRef.set(created)
                created.setRecognitionListener(object : RecognitionListener {
                    override fun onReadyForSpeech(params: Bundle?) {
                        if (!readySignal.isCompleted) readySignal.complete(Unit)
                    }
                    override fun onBeginningOfSpeech() = Unit
                    override fun onRmsChanged(rmsdB: Float) = Unit
                    override fun onBufferReceived(buffer: ByteArray?) = Unit
                    override fun onEndOfSpeech() = Unit
                    override fun onEvent(eventType: Int, params: Bundle?) = Unit
                    override fun onPartialResults(partialResults: Bundle?) {
                        val p = partialResults?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()?.trim().orEmpty()
                        if (p.isNotBlank()) capturedPartial.set(p)
                    }
                    override fun onResults(results: Bundle?) {
                        val text = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()?.trim().orEmpty()
                            .ifBlank { capturedPartial.get() }
                        if (!recognitionFinished.isCompleted) recognitionFinished.complete(Result.success(text))
                    }
                    override fun onError(error: Int) {
                        if (useOnDevice && (error == 13 || error == 12)) {
                            unsupportedOnDeviceTags.add(format.languageTag)
                        }
                        val partial = capturedPartial.get()
                        val res = when {
                            partial.isNotBlank() -> Result.success(partial)
                            error == SpeechRecognizer.ERROR_NO_MATCH || error == SpeechRecognizer.ERROR_SPEECH_TIMEOUT ->
                                Result.success("")
                            error == SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS ->
                                Result.failure(IllegalStateException("Allow Microphone permission in Talk to transcribe voice"))
                            else -> Result.failure(IllegalStateException("SpeechRecognizer error code=$error"))
                        }
                        if (!recognitionFinished.isCompleted) recognitionFinished.complete(res)
                    }
                })

                val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                    putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                    val langTag = format.languageTag.ifBlank { Locale.getDefault().toLanguageTag() }
                    putExtra(RecognizerIntent.EXTRA_LANGUAGE, langTag)
                    putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE, langTag)
                    putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
                    putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
                    if (!useOnDevice) putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, false)
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                        putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE, readPfd)
                        putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_CHANNEL_COUNT, format.channels)
                        putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_ENCODING, AudioFormat.ENCODING_PCM_16BIT)
                        putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_SAMPLING_RATE, format.sampleRateHz)
                    }
                }
                created.startListening(intent)
            }
        }

        override fun feedPcm16(pcm16Bytes: ByteArray) {
            if (!closed.get() && pcm16Bytes.isNotEmpty()) {
                audioQueue.trySend(pcm16Bytes.copyOf())
            }
        }

        override suspend fun finishAndAwaitTranscript(): Result<String> {
            if (closed.compareAndSet(false, true)) {
                audioQueue.close()
            }
            return try {
                withTimeoutOrNull(12_000L) {
                    recognitionFinished.await()
                } ?: capturedPartial.get().trim().takeIf { it.isNotBlank() }?.let {
                    Result.success(it)
                } ?: Result.failure(IllegalStateException("Streaming speech recognition timed out"))
            } finally {
                cleanup()
            }
        }

        override fun cancel() {
            if (closed.compareAndSet(false, true)) {
                audioQueue.close()
            }
            if (!recognitionFinished.isCompleted) {
                recognitionFinished.complete(Result.success(""))
            }
            ioScope.launch { cleanup() }
        }

        private suspend fun cleanup() {
            writerJob.cancel()
            recognizerJob.cancel()
            withContext(NonCancellable + Dispatchers.Main.immediate) {
                runCatching { recognizerRef.getAndSet(null)?.destroy() }
                runCatching { readPfd?.close() }
                runCatching { writePfd?.close() }
            }
        }
    }

    private suspend fun transcribeViaPipe(
        useOnDevice: Boolean,
        pcm16Audio: ByteArray,
        format: AudioFormatConfig
    ): Result<String> {
        val pipe = runCatching { ParcelFileDescriptor.createPipe() }.getOrElse {
            return Result.failure(it)
        }
        val readPfd = pipe[0]
        val writePfd = pipe[1]

        val readySignal = CompletableDeferred<Unit>()
        val recognitionFinished = CompletableDeferred<Unit>()
        val recognizerRef = AtomicReference<SpeechRecognizer?>(null)
        val capturedPartial = AtomicReference("")
        val totalTimeoutMs = 15_000L

        val writerJob = ioScope.launch {
            runCatching {
                withTimeoutOrNull(600L) { readySignal.await() }
                ParcelFileDescriptor.AutoCloseOutputStream(writePfd).use { out ->
                    // Write pre-captured audio immediately in 4 KB chunks (no artificial 1x delay(20L) replay)
                    val chunkBytes = 4096
                    var offset = 0
                    while (offset < pcm16Audio.size && !recognitionFinished.isCompleted) {
                        val end = minOf(offset + chunkBytes, pcm16Audio.size)
                        out.write(pcm16Audio, offset, end - offset)
                        offset = end
                    }
                    // Tiny 80 ms trailing silence + immediate EOF close so recognizer finalizes right away
                    if (!recognitionFinished.isCompleted) {
                        val tailBytes = (format.sampleRateHz * format.channels * 2 * 80) / 1000
                        out.write(ByteArray(tailBytes))
                    }
                    out.flush()
                }
            }.onFailure {
                runCatching { writePfd.close() }
            }
        }

        return try {
            val result = withTimeoutOrNull(totalTimeoutMs) {
                withContext(Dispatchers.Main.immediate) {
                    val created = if (useOnDevice && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                        SpeechRecognizer.createOnDeviceSpeechRecognizer(context)
                    } else {
                        SpeechRecognizer.createSpeechRecognizer(context)
                    }
                    recognizerRef.set(created)

                    suspendCancellableCoroutine<Result<String>> { cont ->
                        val engineTag = if (useOnDevice) "onDevice" else "platform"
                        var lastPartial = ""
                        created.setRecognitionListener(object : RecognitionListener {
                            override fun onReadyForSpeech(params: Bundle?) {
                                if (!readySignal.isCompleted) readySignal.complete(Unit)
                            }
                            override fun onBeginningOfSpeech() = Unit
                            override fun onRmsChanged(rmsdB: Float) = Unit
                            override fun onBufferReceived(buffer: ByteArray?) = Unit
                            override fun onEndOfSpeech() = Unit
                            override fun onPartialResults(partialResults: Bundle?) {
                                val partial = partialResults
                                    ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                                    ?.firstOrNull()
                                    ?.trim()
                                    .orEmpty()
                                if (partial.isNotBlank()) {
                                    lastPartial = partial
                                    capturedPartial.set(partial)
                                }
                            }
                            override fun onEvent(eventType: Int, params: Bundle?) = Unit

                            override fun onResults(results: Bundle?) {
                                if (!recognitionFinished.isCompleted) recognitionFinished.complete(Unit)
                                val text = results
                                    ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                                    ?.firstOrNull()
                                    ?.trim()
                                    .orEmpty()
                                    .ifBlank { lastPartial }
                                if (cont.isActive) cont.resume(Result.success(text))
                            }

                            override fun onError(error: Int) {
                                if (!recognitionFinished.isCompleted) recognitionFinished.complete(Unit)
                                if (useOnDevice && (error == 13 || error == 12)) {
                                    unsupportedOnDeviceTags.add(format.languageTag)
                                }
                                val benignNoMatch = error == SpeechRecognizer.ERROR_NO_MATCH ||
                                    error == SpeechRecognizer.ERROR_SPEECH_TIMEOUT
                                if (!benignNoMatch) {
                                    BuddyTraceBus.record(
                                        category = TraceCategory.STT,
                                        title = "STT Callback Error ($engineTag)",
                                        detail = "errorCode=$error lang=${format.languageTag} partial=\"$lastPartial\"",
                                        level = TraceLevel.ERROR
                                    )
                                }
                                if (!cont.isActive) return
                                if (lastPartial.isNotBlank()) {
                                    cont.resume(Result.success(lastPartial))
                                } else if (error == SpeechRecognizer.ERROR_NO_MATCH ||
                                    error == SpeechRecognizer.ERROR_SPEECH_TIMEOUT
                                ) {
                                    cont.resume(Result.success(""))
                                } else if (error == SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS) {
                                    cont.resume(
                                        Result.failure(
                                            IllegalStateException("Allow Microphone permission in Talk to transcribe voice")
                                        )
                                    )
                                } else {
                                    cont.resume(
                                        Result.failure(
                                            IllegalStateException("SpeechRecognizer error code=$error")
                                        )
                                    )
                                }
                            }
                        })

                        cont.invokeOnCancellation {
                            if (!recognitionFinished.isCompleted) recognitionFinished.complete(Unit)
                            runCatching { created.cancel() }
                        }

                        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                            putExtra(
                                RecognizerIntent.EXTRA_LANGUAGE_MODEL,
                                RecognizerIntent.LANGUAGE_MODEL_FREE_FORM
                            )
                            val langTag = format.languageTag.ifBlank { Locale.getDefault().toLanguageTag() }
                            putExtra(RecognizerIntent.EXTRA_LANGUAGE, langTag)
                            putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE, langTag)
                            putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
                            putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
                            if (!useOnDevice) {
                                putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, false)
                            }
                            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                                putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE, readPfd)
                                putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_CHANNEL_COUNT, format.channels)
                                putExtra(
                                    RecognizerIntent.EXTRA_AUDIO_SOURCE_ENCODING,
                                    AudioFormat.ENCODING_PCM_16BIT
                                )
                                putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_SAMPLING_RATE, format.sampleRateHz)
                            }
                        }
                        created.startListening(intent)
                    }
                }
            }
            val recovered = capturedPartial.get().trim()
            result ?: if (recovered.isNotBlank()) {
                BuddyTraceBus.record(
                    category = TraceCategory.STT,
                    title = "STT Recovered Partial",
                    detail = "\"$recovered\"",
                    level = TraceLevel.INFO
                )
                Result.success(recovered)
            } else {
                Result.failure(IllegalStateException("Speech recognition timed out"))
            }
        } finally {
            if (!recognitionFinished.isCompleted) recognitionFinished.complete(Unit)
            writerJob.cancel()
            withContext(NonCancellable + Dispatchers.Main.immediate) {
                runCatching { recognizerRef.getAndSet(null)?.destroy() }
                runCatching { readPfd.close() }
                runCatching { writePfd.close() }
            }
        }
    }
}

/**
 * Android platform TextToSpeech adapter implementing [TextToSpeechEngine].
 */
@Singleton
class AndroidTextToSpeechEngine @Inject constructor(
    @ApplicationContext private val context: Context
) : TextToSpeechEngine {

    private val _isSpeaking = MutableStateFlow(false)
    override val isSpeaking: StateFlow<Boolean> = _isSpeaking.asStateFlow()

    private val lock = Any()
    @Volatile private var tts: TextToSpeech? = null
    @Volatile private var initDeferred: CompletableDeferred<Boolean>? = null
    @Volatile private var preferredLanguageTag: String = "en-US"

    override fun setLanguageTag(languageTag: String) {
        if (languageTag.isNotBlank()) {
            preferredLanguageTag = languageTag
            tts?.let { applyTtsLocale(it, languageTag) }
        }
    }

    private fun resolveLocale(tag: String): Locale {
        val normalized = tag.trim().lowercase(Locale.US)
        return when {
            normalized.startsWith("ta") -> Locale("ta", "IN")
            normalized.startsWith("hi") -> Locale("hi", "IN")
            normalized.startsWith("te") -> Locale("te", "IN")
            normalized.startsWith("kn") -> Locale("kn", "IN")
            normalized.startsWith("ml") -> Locale("ml", "IN")
            normalized.startsWith("mr") -> Locale("mr", "IN")
            normalized.startsWith("bn") -> Locale("bn", "IN")
            normalized == "en-in" || normalized == "en_in" -> Locale("en", "IN")
            else -> Locale.US
        }
    }

    private fun applyTtsLocale(instance: TextToSpeech, languageTag: String): Locale {
        val requested = resolveLocale(languageTag)
        val availability = runCatching { instance.setLanguage(requested) }
            .getOrDefault(TextToSpeech.LANG_NOT_SUPPORTED)
        if (availability != TextToSpeech.LANG_MISSING_DATA &&
            availability != TextToSpeech.LANG_NOT_SUPPORTED
        ) {
            return requested
        }

        // Try English (India) before falling back to US English for Indic locales
        val fallbackCandidates = if (requested.language != "en") {
            listOf(Locale("en", "IN"), Locale.US)
        } else {
            listOf(Locale.US)
        }

        for (candidate in fallbackCandidates) {
            val code = runCatching { instance.setLanguage(candidate) }
                .getOrDefault(TextToSpeech.LANG_NOT_SUPPORTED)
            if (code != TextToSpeech.LANG_MISSING_DATA && code != TextToSpeech.LANG_NOT_SUPPORTED) {
                BuddyTraceBus.record(
                    category = TraceCategory.TTS,
                    title = "TTS voice missing for ${requested.toLanguageTag()}",
                    detail = "Install ${requested.displayName} voice data in Android TTS settings (code=$availability). Using ${candidate.toLanguageTag()}.",
                    level = TraceLevel.WARN
                )
                return candidate
            }
        }

        BuddyTraceBus.record(
            category = TraceCategory.TTS,
            title = "TTS locale unavailable: ${requested.toLanguageTag()}",
            detail = "code=$availability — forcing en-US fallback",
            level = TraceLevel.WARN
        )
        runCatching { instance.language = Locale.US }
        return Locale.US
    }

    private suspend fun ensureInitialized(): Result<TextToSpeech> {
        tts?.let { existing ->
            val deferred = initDeferred
            if (deferred == null || (deferred.isCompleted && deferred.getCompleted())) {
                return Result.success(existing)
            }
        }

        val deferred = synchronized(lock) {
            initDeferred ?: CompletableDeferred<Boolean>().also { created ->
                initDeferred = created
            }
        }

        if (tts == null) {
            withContext(Dispatchers.Main.immediate) {
                if (tts == null) {
                    tts = TextToSpeech(context) { status ->
                        val ok = status == TextToSpeech.SUCCESS
                        if (ok) {
                            tts?.let { applyTtsLocale(it, preferredLanguageTag) }
                        } else {
                            synchronized(lock) {
                                tts = null
                                initDeferred = null
                            }
                        }
                        deferred.complete(ok)
                    }
                }
            }
        }

        val success = deferred.await()
        val instance = tts
        return if (success && instance != null) {
            Result.success(instance)
        } else {
            synchronized(lock) { initDeferred = null }
            Result.failure(IllegalStateException("Android TextToSpeech initialization failed"))
        }
    }

    override suspend fun speakLocally(text: String): Result<Unit> = speakLocally(text, flush = true)

    override suspend fun speakLocally(text: String, flush: Boolean): Result<Unit> {
        if (text.isBlank()) return Result.success(Unit)
        val instance = ensureInitialized().getOrElse { return Result.failure(it) }
        applyTtsLocale(instance, preferredLanguageTag)
        val utteranceId = UUID.randomUUID().toString()
        val queueMode = if (flush) TextToSpeech.QUEUE_FLUSH else TextToSpeech.QUEUE_ADD

        return suspendCancellableCoroutine { cont ->
            _isSpeaking.value = true
            instance.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                override fun onStart(id: String?) = Unit

                override fun onDone(id: String?) {
                    if (id == utteranceId) {
                        _isSpeaking.value = false
                        if (cont.isActive) cont.resume(Result.success(Unit))
                    }
                }

                @Deprecated("Deprecated in Java")
                override fun onError(id: String?) {
                    if (id == utteranceId) {
                        _isSpeaking.value = false
                        if (cont.isActive) {
                            cont.resume(Result.failure(IllegalStateException("TTS playback error")))
                        }
                    }
                }

                override fun onError(id: String?, errorCode: Int) {
                    if (id == utteranceId) {
                        _isSpeaking.value = false
                        if (cont.isActive) {
                            cont.resume(Result.failure(IllegalStateException("TTS playback error: $errorCode")))
                        }
                    }
                }

                override fun onStop(id: String?, interrupted: Boolean) {
                    if (id == utteranceId) {
                        _isSpeaking.value = false
                        if (cont.isActive) {
                            cont.resume(Result.failure(IllegalStateException("TTS playback interrupted")))
                        }
                    }
                }
            })

            cont.invokeOnCancellation {
                stop()
            }

            val queued = instance.speak(text, queueMode, Bundle(), utteranceId)
            if (queued != TextToSpeech.SUCCESS) {
                _isSpeaking.value = false
                if (cont.isActive) {
                    cont.resume(Result.failure(IllegalStateException("TextToSpeech.speak failed: $queued")))
                }
            }
        }
    }

    override suspend fun synthesizeToPcm(text: String, format: AudioFormatConfig): Result<ByteArray> {
        if (text.isBlank()) return Result.success(ByteArray(0))
        val instance = ensureInitialized().getOrElse { return Result.failure(it) }
        val langTag = format.languageTag.ifBlank { preferredLanguageTag }
        applyTtsLocale(instance, langTag)
        val utteranceId = UUID.randomUUID().toString()
        val tempFile = File.createTempFile("buddy_tts_", ".wav", context.cacheDir)

        return try {
            val synthResult = withTimeoutOrNull(15_000L) {
                suspendCancellableCoroutine<Result<Unit>> { cont ->
                    _isSpeaking.value = true
                    instance.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                        override fun onStart(id: String?) = Unit

                        override fun onDone(id: String?) {
                            if (id == utteranceId) {
                                _isSpeaking.value = false
                                if (cont.isActive) cont.resume(Result.success(Unit))
                            }
                        }

                        @Deprecated("Deprecated in Java")
                        override fun onError(id: String?) {
                            if (id == utteranceId) {
                                _isSpeaking.value = false
                                if (cont.isActive) {
                                    cont.resume(Result.failure(IllegalStateException("TTS synthesis failed")))
                                }
                            }
                        }

                        override fun onError(id: String?, errorCode: Int) {
                            if (id == utteranceId) {
                                _isSpeaking.value = false
                                if (cont.isActive) {
                                    cont.resume(Result.failure(IllegalStateException("TTS synthesis failed: $errorCode")))
                                }
                            }
                        }

                        override fun onStop(id: String?, interrupted: Boolean) {
                            if (id == utteranceId) {
                                _isSpeaking.value = false
                                if (cont.isActive) {
                                    cont.resume(Result.failure(IllegalStateException("TTS synthesis interrupted")))
                                }
                            }
                        }
                    })

                    cont.invokeOnCancellation {
                        stop()
                    }

                    val res = instance.synthesizeToFile(text, Bundle(), tempFile, utteranceId)
                    if (res != TextToSpeech.SUCCESS) {
                        _isSpeaking.value = false
                        if (cont.isActive) {
                            cont.resume(Result.failure(IllegalStateException("synthesizeToFile failed: $res")))
                        }
                    }
                }
            } ?: run {
                _isSpeaking.value = false
                stop()
                runCatching { Log.w("AndroidTtsEngine", "synthesizeToFile timed out after 15s") }
                Result.failure(IllegalStateException("TTS synthesizeToFile timed out"))
            }

            synthResult.map {
                val wavBytes = tempFile.readBytes()
                val pcm = convertWavToPcm16(
                    wavBytes = wavBytes,
                    targetSampleRateHz = format.sampleRateHz,
                    targetChannels = format.channels
                )
                runCatching {
                    Log.i(
                        "AndroidTtsEngine",
                        "Synthesized WAV=${wavBytes.size}B -> PCM=${pcm.size}B (${format.sampleRateHz}Hz ch=${format.channels} lang=$langTag)"
                    )
                }
                BuddyTraceBus.record(
                    category = TraceCategory.TTS,
                    title = "TTS synthesized PCM for ESP32",
                    detail = "lang=$langTag wav=${wavBytes.size}B pcm=${pcm.size}B"
                )
                pcm
            }
        } finally {
            runCatching { tempFile.delete() }
        }
    }

    override fun stop() {
        _isSpeaking.value = false
        runCatching { tts?.stop() }
    }

    override fun shutdown() {
        stop()
        synchronized(lock) {
            runCatching { tts?.shutdown() }
            tts = null
            initDeferred = null
        }
    }

    companion object {
        private const val WAV_HEADER_BYTES = 44

        internal fun stripWavHeader(wavBytes: ByteArray): ByteArray {
            if (wavBytes.size <= WAV_HEADER_BYTES) return ByteArray(0)
            // Locate "data" subchunk if present, else fall back to standard 44-byte RIFF header.
            for (i in 12 until wavBytes.size - 8) {
                if (wavBytes[i] == 'd'.code.toByte() &&
                    wavBytes[i + 1] == 'a'.code.toByte() &&
                    wavBytes[i + 2] == 't'.code.toByte() &&
                    wavBytes[i + 3] == 'a'.code.toByte()
                ) {
                    val dataStart = i + 8
                    if (dataStart <= wavBytes.size) {
                        return wavBytes.copyOfRange(dataStart, wavBytes.size)
                    }
                }
            }
            return wavBytes.copyOfRange(WAV_HEADER_BYTES, wavBytes.size)
        }

        /**
         * Parses a RIFF/WAVE file, converts channels, and resamples PCM-16 audio to
         * [targetSampleRateHz] / [targetChannels] so ESP32-S3 I2S receives the exact contract format.
         */
        internal fun convertWavToPcm16(
            wavBytes: ByteArray,
            targetSampleRateHz: Int,
            targetChannels: Int
        ): ByteArray {
            if (wavBytes.size <= WAV_HEADER_BYTES) return ByteArray(0)
            val isRiff = wavBytes[0] == 'R'.code.toByte() &&
                wavBytes[1] == 'I'.code.toByte() &&
                wavBytes[2] == 'F'.code.toByte() &&
                wavBytes[3] == 'F'.code.toByte()
            val isWave = wavBytes[8] == 'W'.code.toByte() &&
                wavBytes[9] == 'A'.code.toByte() &&
                wavBytes[10] == 'V'.code.toByte() &&
                wavBytes[11] == 'E'.code.toByte()
            if (!isRiff || !isWave) {
                return stripWavHeader(wavBytes)
            }

            var audioFormat = 1
            var numChannels = 1
            var sourceSampleRate = targetSampleRateHz
            var bitsPerSample = 16
            var dataStart = -1
            var dataEnd = -1

            var offset = 12
            while (offset + 8 <= wavBytes.size) {
                val id0 = wavBytes[offset].toInt().toChar()
                val id1 = wavBytes[offset + 1].toInt().toChar()
                val id2 = wavBytes[offset + 2].toInt().toChar()
                val id3 = wavBytes[offset + 3].toInt().toChar()
                val chunkId = "$id0$id1$id2$id3"
                val chunkSize = ByteBuffer.wrap(wavBytes, offset + 4, 4)
                    .order(ByteOrder.LITTLE_ENDIAN)
                    .int
                if (chunkSize < 0) break

                val bodyStart = offset + 8
                val bodyEnd = minOf(bodyStart + chunkSize, wavBytes.size)

                if (chunkId == "fmt " && bodyEnd - bodyStart >= 16) {
                    val fmtBuf = ByteBuffer.wrap(wavBytes, bodyStart, 16)
                        .order(ByteOrder.LITTLE_ENDIAN)
                    audioFormat = fmtBuf.short.toInt() and 0xFFFF
                    numChannels = fmtBuf.short.toInt() and 0xFFFF
                    sourceSampleRate = fmtBuf.int
                    fmtBuf.int // byteRate
                    fmtBuf.short // blockAlign
                    bitsPerSample = fmtBuf.short.toInt() and 0xFFFF
                } else if (chunkId == "data") {
                    dataStart = bodyStart
                    dataEnd = bodyEnd
                    break
                }

                offset = bodyStart + chunkSize + (chunkSize and 1)
            }

            if (dataStart < 0 || dataEnd <= dataStart) {
                return stripWavHeader(wavBytes)
            }
            if (numChannels <= 0 || sourceSampleRate <= 0) {
                return wavBytes.copyOfRange(dataStart, dataEnd)
            }
            if (audioFormat == 1 && bitsPerSample == 16 &&
                sourceSampleRate == targetSampleRateHz && numChannels == targetChannels
            ) {
                return wavBytes.copyOfRange(dataStart, dataEnd)
            }

            val bytesPerSample = when {
                audioFormat == 1 && bitsPerSample == 8 -> 1
                audioFormat == 1 && bitsPerSample == 16 -> 2
                audioFormat == 1 && bitsPerSample == 24 -> 3
                audioFormat == 1 && bitsPerSample == 32 -> 4
                audioFormat == 3 && bitsPerSample == 32 -> 4
                else -> return wavBytes.copyOfRange(dataStart, dataEnd)
            }

            val bytesPerSourceFrame = numChannels * bytesPerSample
            val sourceFrameCount = (dataEnd - dataStart) / bytesPerSourceFrame
            if (sourceFrameCount <= 0) return ByteArray(0)

            val monoSamples = ShortArray(sourceFrameCount)
            val dataBuf = ByteBuffer.wrap(wavBytes, dataStart, sourceFrameCount * bytesPerSourceFrame)
                .order(ByteOrder.LITTLE_ENDIAN)
            for (i in 0 until sourceFrameCount) {
                var sum = 0
                for (ch in 0 until numChannels) {
                    val sample16 = when {
                        audioFormat == 3 && bitsPerSample == 32 ->
                            (dataBuf.float.coerceIn(-1f, 1f) * 32767f).toInt()
                        bitsPerSample == 8 ->
                            ((dataBuf.get().toInt() and 0xFF) - 128) shl 8
                        bitsPerSample == 24 -> {
                            val b0 = dataBuf.get().toInt() and 0xFF
                            val b1 = dataBuf.get().toInt() and 0xFF
                            val b2 = dataBuf.get().toInt()
                            ((b2 shl 16) or (b1 shl 8) or b0) shr 8
                        }
                        bitsPerSample == 32 ->
                            dataBuf.int shr 16
                        else -> dataBuf.short.toInt()
                    }
                    sum += sample16
                }
                monoSamples[i] = (sum / numChannels).coerceIn(-32768, 32767).toShort()
            }

            val resampledCount = if (sourceSampleRate == targetSampleRateHz) {
                sourceFrameCount
            } else {
                ((sourceFrameCount.toLong() * targetSampleRateHz) / sourceSampleRate)
                    .toInt()
                    .coerceAtLeast(1)
            }

            val outBytes = ByteArray(resampledCount * targetChannels * 2)
            val outBuf = ByteBuffer.wrap(outBytes).order(ByteOrder.LITTLE_ENDIAN)
            for (i in 0 until resampledCount) {
                val sample = if (sourceSampleRate == targetSampleRateHz) {
                    monoSamples[i]
                } else {
                    val srcPos = i.toDouble() * sourceSampleRate / targetSampleRateHz
                    val idx0 = srcPos.toInt().coerceIn(0, sourceFrameCount - 1)
                    val idx1 = (idx0 + 1).coerceIn(0, sourceFrameCount - 1)
                    val frac = srcPos - idx0
                    val interp = monoSamples[idx0] * (1.0 - frac) + monoSamples[idx1] * frac
                    interp.toInt().coerceIn(-32768, 32767).toShort()
                }
                repeat(targetChannels) {
                    outBuf.putShort(sample)
                }
            }
            return outBytes
        }
    }
}
