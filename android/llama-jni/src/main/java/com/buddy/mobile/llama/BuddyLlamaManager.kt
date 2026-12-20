package com.buddy.mobile.llama

import android.content.Context
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.withContext
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Thread-safe manager owning the single native inference thread and active model handle.
 *
 * Guarantees inference never runs on the Android main thread, initializes ggml backends once
 * using `ApplicationContext.applicationInfo.nativeLibraryDir`, and protects native handles
 * against concurrent unload/use-after-free.
 */
@Singleton
class BuddyLlamaManager internal constructor(
    private val nativeLibDirProvider: () -> String?,
    private val clientFactory: () -> LlamaNativeClient
) {

    @Inject
    constructor(@ApplicationContext context: Context) : this(
        nativeLibDirProvider = { context.applicationInfo?.nativeLibraryDir },
        clientFactory = { BuddyLlama() }
    )

    private val inferenceExecutor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, NATIVE_THREAD_NAME).apply { isDaemon = true }
    }
    private val inferenceDispatcher: CoroutineDispatcher = inferenceExecutor.asCoroutineDispatcher()

    private val activeHandle = AtomicLong(0L)
    private val backendInitialized = AtomicBoolean(false)
    private val llama: LlamaNativeClient by lazy(LazyThreadSafetyMode.SYNCHRONIZED) { clientFactory() }

    /**
     * Initializes ggml/llama native backends once on the dedicated native thread using the
     * application's nativeLibraryDir so dynamic ggml CPU variants can be loaded on Android.
     */
    suspend fun ensureBackendInitialized(): Unit = withContext(inferenceDispatcher) {
        initializeBackendOnNativeThread()
    }

    suspend fun loadModel(modelPath: String, contextSize: Int, threads: Int): Result<Long> =
        withContext(inferenceDispatcher) {
            runCatching {
                initializeBackendOnNativeThread()
                val existing = activeHandle.getAndSet(0L)
                if (existing != 0L) {
                    llama.unloadModel(existing)
                }
                val newHandle = llama.initializeModel(modelPath, contextSize, threads)
                check(newHandle != 0L) { "Native initializeModel returned null handle" }
                activeHandle.set(newHandle)
                newHandle
            }
        }

    suspend fun generateResponse(prompt: String, maxTokens: Int): Result<String> =
        withContext(inferenceDispatcher) {
            runCatching {
                val handle = activeHandle.get()
                check(handle != 0L) { "No active model loaded" }
                llama.generateResponse(handle, prompt, maxTokens)
            }
        }

    suspend fun generateStreaming(
        prompt: String,
        maxTokens: Int,
        callback: TokenStreamCallback
    ): Result<Int> = withContext(inferenceDispatcher) {
        val handle = activeHandle.get()
        if (handle == 0L) {
            val err = IllegalStateException("No active model loaded")
            callback.onError(err.message ?: "No active model loaded")
            return@withContext Result.failure(err)
        }
        runCatching {
            val status = llama.generateStreaming(handle, prompt, maxTokens, callback)
            if (status != 0) {
                throw IllegalStateException("Native streaming failed with status=$status")
            }
            status
        }.onFailure { throwable ->
            // Native code invokes callback.onError when returning -1 for runtime failures,
            // so only surface uncaught exceptions that bypassed the native error callback.
            if (throwable !is IllegalStateException || throwable.message?.startsWith("Native streaming failed") != true) {
                callback.onError(throwable.message ?: "Native streaming error")
            }
        }
    }

    suspend fun getModelInformation(): Result<String> = withContext(inferenceDispatcher) {
        runCatching {
            val handle = activeHandle.get()
            check(handle != 0L) { "No active model loaded" }
            llama.getModelInformation(handle)
        }
    }

    suspend fun getNativeMemoryUsage(): Long = withContext(inferenceDispatcher) {
        llama.getNativeMemoryUsage()
    }

    suspend fun clearKvCache(): Unit = withContext(inferenceDispatcher) {
        val handle = activeHandle.get()
        if (handle != 0L) {
            llama.clearKvCache(handle)
        }
    }

    suspend fun unloadActiveModel(): Unit = withContext(inferenceDispatcher) {
        val handle = activeHandle.getAndSet(0L)
        if (handle != 0L) {
            llama.unloadModel(handle)
        }
    }

    /**
     * Signals the active native session to stop token generation without blocking on the
     * single-thread inference dispatcher (which is actively running generation).
     */
    fun requestStop() {
        val handle = activeHandle.get()
        if (handle != 0L) {
            llama.stopGeneration(handle)
        }
    }

    fun hasActiveModel(): Boolean = activeHandle.get() != 0L

    fun activeModelHandle(): Long = activeHandle.get()

    fun isBackendInitialized(): Boolean = backendInitialized.get()

    private fun initializeBackendOnNativeThread() {
        if (backendInitialized.compareAndSet(false, true)) {
            try {
                llama.initializeBackend(nativeLibDirProvider())
            } catch (t: Throwable) {
                backendInitialized.set(false)
                throw t
            }
        }
    }

    companion object {
        const val NATIVE_THREAD_NAME: String = "buddy-llama-native"
    }
}
