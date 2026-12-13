package com.buddy.mobile.llama

import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

class BuddyLlamaManagerTest {

    private class FakeLlamaNativeClient : LlamaNativeClient {
        val backendInitCount = AtomicInteger(0)
        var lastNativeLibDir: String? = null
        val threadNames = mutableListOf<String>()
        val unloadedHandles = mutableListOf<Long>()
        val stoppedHandles = mutableListOf<Long>()
        val stopFlag = AtomicBoolean(false)
        var nextHandle = 100L
        var nativeMemBytes = 64L * 1024L * 1024L

        override fun initializeBackend(nativeLibDir: String?) {
            backendInitCount.incrementAndGet()
            lastNativeLibDir = nativeLibDir
            threadNames.add(Thread.currentThread().name)
        }

        override fun initializeModel(modelPath: String, contextSize: Int, threads: Int): Long {
            threadNames.add(Thread.currentThread().name)
            return nextHandle++
        }

        override fun generateResponse(handle: Long, prompt: String, maxTokens: Int): String {
            threadNames.add(Thread.currentThread().name)
            return "Hello from $handle: $prompt"
        }

        override fun generateStreaming(
            handle: Long,
            prompt: String,
            maxTokens: Int,
            callback: TokenStreamCallback
        ): Int {
            threadNames.add(Thread.currentThread().name)
            stopFlag.set(false)
            callback.onToken("Hi ")
            if (!stopFlag.get()) {
                callback.onToken("Buddy")
            }
            callback.onCompleted()
            return 0
        }

        override fun stopGeneration(handle: Long) {
            stopFlag.set(true)
            stoppedHandles.add(handle)
        }

        override fun unloadModel(handle: Long) {
            threadNames.add(Thread.currentThread().name)
            unloadedHandles.add(handle)
        }

        override fun getModelInformation(handle: Long): String {
            threadNames.add(Thread.currentThread().name)
            return """{"description":"Qwen2.5-0.5B","n_ctx_train":32768,"n_ctx_active":2048,"model_size_bytes":400000000,"n_params":500000000,"vocab_size":151936,"backends":"CPU"}"""
        }

        override fun getNativeMemoryUsage(): Long = nativeMemBytes
    }

    @Test
    fun `initializes backend once with nativeLibraryDir on dedicated native thread`() = runTest {
        val fake = FakeLlamaNativeClient()
        val manager = BuddyLlamaManager(
            nativeLibDirProvider = { "/data/app/com.buddy.mobile.ai/lib/arm64" },
            clientFactory = { fake }
        )

        val h1 = manager.loadModel("/models/qwen.gguf", 2048, 4).getOrThrow()
        val h2 = manager.loadModel("/models/qwen2.gguf", 1024, 2).getOrThrow()

        assertEquals(100L, h1)
        assertEquals(101L, h2)
        assertEquals(1, fake.backendInitCount.get())
        assertEquals("/data/app/com.buddy.mobile.ai/lib/arm64", fake.lastNativeLibDir)
        assertEquals(listOf(100L), fake.unloadedHandles)
        assertTrue(fake.threadNames.all { it == BuddyLlamaManager.NATIVE_THREAD_NAME })
        assertTrue(manager.hasActiveModel())
        assertTrue(manager.isBackendInitialized())
    }

    @Test
    fun `streaming generation and stop unload lifecycle work cleanly`() = runTest {
        val fake = FakeLlamaNativeClient()
        val manager = BuddyLlamaManager(
            nativeLibDirProvider = { "/lib/arm64" },
            clientFactory = { fake }
        )

        assertTrue(manager.generateResponse("hi", 16).isFailure)

        manager.loadModel("/models/qwen.gguf", 2048, 4).getOrThrow()

        val tokens = mutableListOf<String>()
        var completed = false
        val status = manager.generateStreaming("Hello", 32, object : TokenStreamCallback {
            override fun onToken(token: String) {
                tokens.add(token)
                manager.requestStop()
            }

            override fun onCompleted() {
                completed = true
            }

            override fun onError(errorMessage: String) {
                throw AssertionError("Unexpected error: $errorMessage")
            }
        }).getOrThrow()

        assertEquals(0, status)
        assertEquals(listOf("Hi "), tokens)
        assertTrue(completed)
        assertEquals(listOf(100L), fake.stoppedHandles)

        val info = manager.getModelInformation().getOrThrow()
        assertTrue(info.contains("Qwen2.5-0.5B"))
        assertEquals(64L * 1024L * 1024L, manager.getNativeMemoryUsage())

        manager.unloadActiveModel()
        assertFalse(manager.hasActiveModel())
        assertEquals(listOf(100L), fake.unloadedHandles)
    }
}
