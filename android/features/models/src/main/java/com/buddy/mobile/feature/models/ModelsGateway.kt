package com.buddy.mobile.feature.models

import kotlinx.coroutines.flow.Flow

data class DeviceModelProfileUi(
    val totalRamGb: Double = 0.0,
    val availableRamMb: Long = 0L,
    val thermalState: String = "NOMINAL",
    val recommendedTier: String = "Unknown",
    val maxContextCap: Int = 2048,
    val lowMemoryWarning: Boolean = false
)

data class ModelCatalogItemUi(
    val modelId: String,
    val displayName: String,
    val quantization: String,
    val sizeMb: Int,
    val minRamGb: Int,
    val maxContextTokens: Int,
    val license: String,
    val signatureVerified: Boolean,
    val sha256Verified: Boolean,
    val isInstalled: Boolean,
    val isActive: Boolean
)

data class ModelsSnapshot(
    val deviceProfile: DeviceModelProfileUi = DeviceModelProfileUi(),
    val activeModelId: String? = null,
    val previousModelId: String? = null,
    val catalog: List<ModelCatalogItemUi> = emptyList()
)

/**
 * Decoupled gateway allowing :features:models to surface model-manager capabilities
 * without compile-time coupling to model-manager's internal implementation details.
 */
interface ModelsGateway {
    fun observeSnapshot(): Flow<ModelsSnapshot>
    suspend fun refreshProfileAndCatalog(): Result<Unit>
    suspend fun downloadAndVerifyModel(modelId: String, wifiOnly: Boolean): Result<Unit>
    suspend fun activateModel(modelId: String): Result<Unit>
    suspend fun runBenchmark(modelId: String): Result<String>
    suspend fun rollbackModel(): Result<Unit>
    suspend fun unloadActiveModel(): Result<Unit>
}
