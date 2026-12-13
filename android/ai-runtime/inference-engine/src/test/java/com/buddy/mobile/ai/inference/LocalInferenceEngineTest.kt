package com.buddy.mobile.ai.inference

import com.buddy.mobile.llama.TokenStreamCallback
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicBoolean

class LocalInferenceEngineTest {

    private class FakeLlamaInferenceBackend : LlamaInferenceBackend {
        var loaded = false
        var failLoad = false
        var tokenDelayMs = 0L
        var tokensToEmit = listOf("Hello", " ", "Buddy", "!")
        var stopCalled = AtomicBoolean(false)
        var memoryBytes = 128_000_000L

        override suspend fun loadModel(modelPath: String, contextSize: Int, threads: Int): Result<Long> {
            if (failLoad) {
                loaded = false
                return Result.failure(IllegalStateException("Corrupt GGUF"))
            }
            loaded = true
            return Result.success(1L)
        }

        override suspend fun unloadActiveModel() {
            loaded = false
        }

        override suspend fun generateResponse(prompt: String, maxTokens: Int): Result<String> {
            return Result.success(tokensToEmit.joinToString(""))
        }

        override suspend fun generateStreaming(
            prompt: String,
            maxTokens: Int,
            callback: TokenStreamCallback
        ): Result<Int> {
            stopCalled.set(false)
            for (token in tokensToEmit) {
                if (stopCalled.get()) break
                if (tokenDelayMs > 0L) delay(tokenDelayMs)
                if (stopCalled.get()) break
                callback.onToken(token)
            }
            callback.onCompleted()
            return Result.success(0)
        }

        override suspend fun getModelInformation(): Result<String> = Result.success(
            """{"description":"Qwen2.5-1.5B-Instruct","n_ctx_train":32768,"n_ctx_active":2048,"model_size_bytes":1048576000,"n_params":1540000000,"vocab_size":151936,"backends":"CPU"}"""
        )

        override suspend fun getNativeMemoryUsage(): Long = memoryBytes

        override fun requestStop() {
            stopCalled.set(true)
        }

        override fun hasActiveModel(): Boolean = loaded
    }

    @Test
    fun `loadModel parses native metadata and updates state`() = runTest {
        val backend = FakeLlamaInferenceBackend()
        val engine = LlamaLocalInferenceEngine(backend)

        assertEquals(InferenceState.Unloaded, engine.state.value)

        val info = engine.loadModel("qwen-1.5b", "/data/models/qwen.gguf", 2048, 4).getOrThrow()
        assertEquals("qwen-1.5b", info.modelId)
        assertEquals("Qwen2.5-1.5B-Instruct", info.description)
        assertEquals(2048, info.activeContextSize)
        assertEquals(32768, info.trainedContextSize)
        assertEquals("CPU", info.backends)
        assertTrue(engine.state.value is InferenceState.Ready)
        assertEquals(128_000_000L, engine.getNativeMemoryUsageBytes())
    }

    @Test
    fun `loadModel failure transitions state to Error`() = runTest {
        val backend = FakeLlamaInferenceBackend().apply { failLoad = true }
        val engine = LlamaLocalInferenceEngine(backend)

        val result = engine.loadModel("bad", "/data/models/bad.gguf", 1024, 2)
        assertTrue(result.isFailure)
        assertTrue(engine.state.value is InferenceState.Error)
        assertNull(engine.activeModelInfo)
    }

    @Test
    fun `generateStream emits started tokens and completed then returns Ready`() = runTest {
        val backend = FakeLlamaInferenceBackend()
        val engine = LlamaLocalInferenceEngine(backend)
        engine.loadModel("qwen-0.5b", "/models/qwen.gguf", 1024, 4).getOrThrow()

        val events = engine.generateStream(
            InferenceRequest(requestId = "req-1", prompt = "Say hi", maxTokens = 64, robotId = "robot-a")
        ).toList()

        assertTrue(events.first() is InferenceTokenEvent.Started)
        val tokenTexts = events.filterIsInstance<InferenceTokenEvent.Token>().map { it.text }
        assertEquals(listOf("Hello", " ", "Buddy", "!"), tokenTexts)
        val completed = events.last() as InferenceTokenEvent.Completed
        assertEquals("Hello Buddy!", completed.fullText)
        assertEquals(4, completed.tokenCount)
        assertEquals(false, completed.cancelled)
        assertTrue(engine.state.value is InferenceState.Ready)
    }

    @Test
    fun `downstream flow cancellation stops native backend and recovers cleanly`() = runTest {
        val backend = FakeLlamaInferenceBackend().apply { tokenDelayMs = 20L }
        val engine = LlamaLocalInferenceEngine(backend)
        engine.loadModel("qwen-0.5b", "/models/qwen.gguf", 1024, 4).getOrThrow()

        // Collect Started + 1 Token then cancel downstream
        val partial = engine.generateStream(
            InferenceRequest(requestId = "req-cancel", prompt = "Long answer", maxTokens = 64)
        ).take(2).toList()

        assertEquals(2, partial.size)
        assertTrue(backend.stopCalled.get())
        assertTrue(engine.state.value is InferenceState.Ready)

        // Subsequent request succeeds cleanly
        val reply = engine.generateResponse(
            InferenceRequest(requestId = "req-next", prompt = "Hi again", maxTokens = 32)
        ).getOrThrow()
        assertEquals("Hello Buddy!", reply)
    }

    @Test
    fun `explicit cancelGeneration stops active stream`() = runTest {
        val backend = FakeLlamaInferenceBackend().apply {
            tokenDelayMs = 30L
            tokensToEmit = listOf("One", "Two", "Three", "Four")
        }
        val engine = LlamaLocalInferenceEngine(backend)
        engine.loadModel("qwen-0.5b", "/models/qwen.gguf", 1024, 4).getOrThrow()

        val collected = mutableListOf<InferenceTokenEvent>()
        val job = launch {
            engine.generateStream(InferenceRequest("req-2", "Count", 32)).collect { event ->
                collected.add(event)
                if (event is InferenceTokenEvent.Token && event.tokenIndex == 0) {
                    engine.cancelGeneration("req-2")
                }
            }
        }
        job.join()

        val completed = collected.filterIsInstance<InferenceTokenEvent.Completed>().single()
        assertTrue(completed.cancelled)
        assertTrue(completed.tokenCount < 4)
        assertTrue(engine.state.value is InferenceState.Ready)
    }

    @Test
    fun `unloadModel rejects subsequent inference until reloaded`() = runTest {
        val backend = FakeLlamaInferenceBackend()
        val engine = LlamaLocalInferenceEngine(backend)
        engine.loadModel("qwen-0.5b", "/models/qwen.gguf", 1024, 4).getOrThrow()
        engine.unloadModel()

        assertEquals(InferenceState.Unloaded, engine.state.value)
        val events = engine.generateStream(InferenceRequest("req-3", "Hi", 16)).toList()
        assertTrue(events.single() is InferenceTokenEvent.Failed)
    }
}
