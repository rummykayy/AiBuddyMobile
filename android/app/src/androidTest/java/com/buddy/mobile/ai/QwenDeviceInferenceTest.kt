package com.buddy.mobile.ai

import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.buddy.mobile.ai.inference.BuddyLlamaRuntimeBackend
import com.buddy.mobile.ai.inference.InferenceRequest
import com.buddy.mobile.ai.inference.InferenceState
import com.buddy.mobile.ai.inference.InferenceTokenEvent
import com.buddy.mobile.ai.inference.LlamaLocalInferenceEngine
import com.buddy.mobile.ai.inference.LocalInferenceEngine
import com.buddy.mobile.llama.BuddyLlamaManager
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

@RunWith(AndroidJUnit4::class)
class QwenDeviceInferenceTest {

    @Test
    fun qwen05bLocalInferenceProducesGreetingAndLogsMetrics() = runBlocking {
        val targetContext = InstrumentationRegistry.getInstrumentation().targetContext
        val modelsDir = targetContext.getExternalFilesDir("models")
        val primaryModelFile = File(modelsDir, MODEL_FILE_NAME)
        val fallbackModelFile = File(FALLBACK_MODEL_PATH)
        val modelFile = if (primaryModelFile.exists()) primaryModelFile else fallbackModelFile

        assertTrue(
            "Expected Qwen2.5 GGUF model at ${primaryModelFile.absolutePath} (or $FALLBACK_MODEL_PATH)",
            modelFile.exists() && modelFile.isFile && modelFile.length() > 0L
        )

        val llamaManager = BuddyLlamaManager(targetContext.applicationContext)
        val engine: LocalInferenceEngine = LlamaLocalInferenceEngine(
            BuddyLlamaRuntimeBackend(llamaManager)
        )

        try {
            val loadStartNs = System.nanoTime()
            val modelInfo = engine.loadModel(
                modelId = MODEL_ID,
                modelPath = modelFile.absolutePath,
                contextSize = 1024,
                threads = 4
            ).getOrThrow()
            val loadDurationMs = (System.nanoTime() - loadStartNs) / 1_000_000L

            logLine("Loaded model=${modelInfo.modelId} path=${modelInfo.modelPath} loadMs=$loadDurationMs")
            logLine(
                "ModelInfo: description=${modelInfo.description}, activeCtx=${modelInfo.activeContextSize}, " +
                    "trainCtx=${modelInfo.trainedContextSize}, sizeBytes=${modelInfo.modelSizeBytes}, " +
                    "params=${modelInfo.parameterCount}, vocab=${modelInfo.vocabSize}, backends=${modelInfo.backends}"
            )

            val prompt = buildString {
                append("<|im_start|>system\n")
                append("You are Buddy.<|im_end|>\n")
                append("<|im_start|>user\n")
                append("Reply with a short greeting.<|im_end|>\n")
                append("<|im_start|>assistant\n")
            }

            val streamStartNs = System.nanoTime()
            var firstTokenNs = 0L
            var completedEvent: InferenceTokenEvent.Completed? = null

            engine.generateStream(
                InferenceRequest(
                    requestId = "qwen-device-test-1",
                    prompt = prompt,
                    maxTokens = 32,
                    robotId = "device-pilot"
                )
            ).collect { event ->
                when (event) {
                    is InferenceTokenEvent.Started -> Unit
                    is InferenceTokenEvent.Token -> {
                        if (firstTokenNs == 0L) {
                            firstTokenNs = System.nanoTime()
                        }
                    }
                    is InferenceTokenEvent.Completed -> {
                        completedEvent = event
                    }
                    is InferenceTokenEvent.Failed -> {
                        fail("Inference failed: ${event.errorMessage}")
                    }
                }
            }

            val totalDurationMs = ((System.nanoTime() - streamStartNs) / 1_000_000L).coerceAtLeast(1L)
            val ttftMs = if (firstTokenNs > 0L) {
                ((firstTokenNs - streamStartNs) / 1_000_000L).coerceAtLeast(0L)
            } else {
                -1L
            }
            val completed = completedEvent ?: error("Missing InferenceTokenEvent.Completed")
            val tokPerSec = (completed.tokenCount * 1000.0) / totalDurationMs.toDouble()
            val nativeRssBytes = engine.getNativeMemoryUsageBytes()
            val nativeRssMb = nativeRssBytes / (1024.0 * 1024.0)

            logLine(
                "Metrics: ttftMs=$ttftMs totalMs=$totalDurationMs tokens=${completed.tokenCount} " +
                    "tokPerSec=${"%.2f".format(tokPerSec)} nativeRssBytes=$nativeRssBytes (${"%.2f".format(nativeRssMb)} MB)"
            )
            logLine("Response: ${completed.fullText.trim()}")

            assertTrue("Expected at least 1 generated token", completed.tokenCount > 0)
            assertTrue("Expected non-blank response from Qwen2.5", completed.fullText.isNotBlank())
        } finally {
            withContext(NonCancellable) {
                engine.unloadModel()
            }
            assertEquals(InferenceState.Unloaded, engine.state.value)
            logLine("Unloaded model cleanly.")
        }
    }

    private fun logLine(message: String) {
        Log.i(TAG, message)
        println("[$TAG] $message")
    }

    private companion object {
        const val TAG = "BuddyDeviceTest"
        const val MODEL_ID = "qwen2.5-0.5b-instruct-q4_k_m"
        const val MODEL_FILE_NAME = "qwen2.5-0.5b-instruct-q4_k_m.gguf"
        const val FALLBACK_MODEL_PATH =
            "/sdcard/Android/data/com.buddy.mobile.ai.debug/files/models/$MODEL_FILE_NAME"
    }
}
