package com.buddy.mobile.ai.modelmanager

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.File
import javax.inject.Inject
import javax.inject.Singleton

data class ActivatedModelSlot(
    val manifest: ModelManifest,
    val filePath: String,
    val contextSize: Int,
    val threads: Int,
    val activatedAtMs: Long
)

data class ModelActivationState(
    val activeSlot: ActivatedModelSlot? = null,
    val previousSlot: ActivatedModelSlot? = null,
    val lastRollbackReason: String? = null
)

/**
 * Coordinates verified model staging, smoke-benchmark qualification, and instant rollback
 * to the last known working model if an update fails verification or smoke testing.
 */
@Singleton
class ModelActivationManager @Inject constructor(
    private val manifestVerifier: ModelManifestVerifier
) {
    private val mutex = Mutex()
    private val _state = MutableStateFlow(ModelActivationState())
    val state: StateFlow<ModelActivationState> = _state.asStateFlow()

    suspend fun activateWithVerification(
        manifest: ModelManifest,
        candidateFile: File,
        publicKeyBase64: String,
        contextSize: Int,
        threads: Int,
        requireCommercialLicense: Boolean = true,
        smokeTest: suspend (file: File, contextSize: Int, threads: Int) -> Boolean
    ): Result<ActivatedModelSlot> = mutex.withLock {
        val verification = manifestVerifier.verify(
            manifest = manifest,
            modelFile = candidateFile,
            publicKeyBase64 = publicKeyBase64,
            requireCommercialLicense = requireCommercialLicense
        )
        if (verification is ManifestVerificationResult.Failed) {
            return@withLock Result.failure(
                IllegalArgumentException("Verification failed [${verification.reason}]: ${verification.message}")
            )
        }

        val currentState = _state.value
        val previousWorking = currentState.activeSlot

        val smokePassed = runCatching {
            smokeTest(candidateFile, contextSize, threads)
        }.getOrDefault(false)

        if (!smokePassed) {
            _state.value = currentState.copy(
                activeSlot = previousWorking,
                lastRollbackReason = "Smoke benchmark failed for ${manifest.modelId}; kept previous working model"
            )
            return@withLock Result.failure(
                IllegalStateException("Smoke test failed for ${manifest.modelId}; rolled back to previous slot")
            )
        }

        val newSlot = ActivatedModelSlot(
            manifest = manifest,
            filePath = candidateFile.absolutePath,
            contextSize = contextSize,
            threads = threads,
            activatedAtMs = System.currentTimeMillis()
        )
        _state.value = ModelActivationState(
            activeSlot = newSlot,
            previousSlot = previousWorking,
            lastRollbackReason = null
        )
        Result.success(newSlot)
    }

    suspend fun rollbackToPrevious(reason: String): Result<ActivatedModelSlot> = mutex.withLock {
        val currentState = _state.value
        val fallback = currentState.previousSlot
            ?: return@withLock Result.failure(IllegalStateException("No previous working model available for rollback"))

        _state.value = ModelActivationState(
            activeSlot = fallback,
            previousSlot = null,
            lastRollbackReason = reason
        )
        Result.success(fallback)
    }
}
