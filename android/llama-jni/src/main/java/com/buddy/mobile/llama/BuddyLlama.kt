package com.buddy.mobile.llama

/**
 * Callback interface invoked from native JNI inference threads for token streaming.
 */
interface TokenStreamCallback {
    fun onToken(token: String)
    fun onCompleted()
    fun onError(errorMessage: String)
}

/**
 * Contract for low-level native llama.cpp operations, enabling JVM unit testing without
 * loading the Android arm64-v8a shared library.
 */
interface LlamaNativeClient {
    fun initializeBackend(nativeLibDir: String?)
    fun initializeModel(modelPath: String, contextSize: Int, threads: Int): Long
    fun generateResponse(handle: Long, prompt: String, maxTokens: Int): String
    fun generateStreaming(
        handle: Long,
        prompt: String,
        maxTokens: Int,
        callback: TokenStreamCallback
    ): Int
    fun stopGeneration(handle: Long)
    fun clearKvCache(handle: Long) {}
    fun unloadModel(handle: Long)
    fun getModelInformation(handle: Long): String
    fun getNativeMemoryUsage(): Long
}

/**
 * Low-level JNI wrapper around the native `buddy_llama_jni` library.
 *
 * All native calls are blocking and MUST only be invoked from a dedicated single-thread
 * native inference dispatcher, never from the Android main thread.
 */
class BuddyLlama : LlamaNativeClient {

    companion object {
        init {
            System.loadLibrary("buddy_llama_jni")
        }
    }

    override fun initializeBackend(nativeLibDir: String?) {
        nativeInitializeBackend(nativeLibDir)
    }

    override fun initializeModel(modelPath: String, contextSize: Int, threads: Int): Long {
        require(modelPath.isNotBlank()) { "modelPath must not be blank" }
        require(contextSize > 0) { "contextSize must be positive" }
        require(threads > 0) { "threads must be positive" }
        return nativeInitializeModel(modelPath, contextSize, threads)
    }

    override fun generateResponse(handle: Long, prompt: String, maxTokens: Int): String {
        require(handle != 0L) { "Invalid native model handle" }
        require(prompt.isNotBlank()) { "prompt must not be blank" }
        require(maxTokens > 0) { "maxTokens must be positive" }
        return nativeGenerateResponse(handle, prompt, maxTokens)
    }

    override fun generateStreaming(
        handle: Long,
        prompt: String,
        maxTokens: Int,
        callback: TokenStreamCallback
    ): Int {
        require(handle != 0L) { "Invalid native model handle" }
        require(prompt.isNotBlank()) { "prompt must not be blank" }
        require(maxTokens > 0) { "maxTokens must be positive" }
        return nativeGenerateStreaming(handle, prompt, maxTokens, callback)
    }

    override fun stopGeneration(handle: Long) {
        if (handle != 0L) {
            nativeStopGeneration(handle)
        }
    }

    override fun clearKvCache(handle: Long) {
        if (handle != 0L) {
            nativeClearKvCache(handle)
        }
    }

    override fun unloadModel(handle: Long) {
        if (handle != 0L) {
            nativeUnloadModel(handle)
        }
    }

    override fun getModelInformation(handle: Long): String {
        require(handle != 0L) { "Invalid native model handle" }
        return nativeGetModelInformation(handle)
    }

    override fun getNativeMemoryUsage(): Long = nativeGetNativeMemoryUsage()

    private external fun nativeInitializeBackend(nativeLibDir: String?)

    private external fun nativeInitializeModel(
        modelPath: String,
        contextSize: Int,
        threads: Int
    ): Long

    private external fun nativeGenerateResponse(
        handle: Long,
        prompt: String,
        maxTokens: Int
    ): String

    private external fun nativeGenerateStreaming(
        handle: Long,
        prompt: String,
        maxTokens: Int,
        callback: TokenStreamCallback
    ): Int

    private external fun nativeStopGeneration(handle: Long)

    private external fun nativeClearKvCache(handle: Long)

    private external fun nativeUnloadModel(handle: Long)

    private external fun nativeGetModelInformation(handle: Long): String

    private external fun nativeGetNativeMemoryUsage(): Long
}
